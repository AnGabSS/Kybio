package mihon.core.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import mihon.core.sync.codec.CorruptedSnapshotException
import mihon.core.sync.codec.SyncSnapshotCodec
import mihon.core.sync.codec.UnsupportedSchemaVersionException
import mihon.core.sync.merge.ThreeWaySyncMerger
import mihon.core.sync.storage.AuthExpiredException
import mihon.core.sync.storage.RemoteConflictException
import mihon.core.sync.storage.RemoteRevision
import mihon.core.sync.storage.RemoteVersionInfo
import mihon.core.sync.storage.SyncStorage
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.model.isEmpty
import mihon.domain.sync.repository.SyncRepository
import mihon.domain.sync.service.SyncPreferences
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

enum class SyncTrigger {
    MANUAL,
    APP_START,
    APP_BACKGROUND,
    READER_EXIT,
    DEBOUNCED_EDIT,
    NETWORK_RECONNECT,
    SIGN_IN,
    EXIT_FLUSH,
}

enum class FirstSyncResolution {
    MERGE,
    USE_REMOTE,
    USE_LOCAL,
}

enum class SyncError {
    AUTH_EXPIRED,
    NETWORK_UNAVAILABLE,
    CORRUPTED_REMOTE,
    UNSUPPORTED_SCHEMA,
    UNKNOWN,
}

data class SnapshotSummary(
    val favoriteCount: Int,
    val readChapterCount: Int,
    val categoryCount: Int,
    val updatedAtEpochMs: Long,
)

sealed interface SyncUiState {
    data object Disconnected : SyncUiState

    data class Idle(
        val lastSyncAtEpochMs: Long,
        val hasPendingChanges: Boolean,
    ) : SyncUiState

    data object Syncing : SyncUiState

    data class NeedsFirstSyncChoice(
        val local: SnapshotSummary,
        val remote: SnapshotSummary,
    ) : SyncUiState

    data class Error(
        val error: SyncError,
        val message: String,
        val hasPendingChanges: Boolean,
    ) : SyncUiState
}

class SyncCoordinator(
    private val scope: CoroutineScope,
    private val syncRepository: SyncRepository,
    private val codec: SyncSnapshotCodec,
    private val merger: ThreeWaySyncMerger,
    private val storage: SyncStorage,
    private val baseStore: LocalBaseSnapshotStore,
    private val syncPreferences: SyncPreferences,
    private val safetyBackupHook: SafetyBackupHook,
    private val appVersion: String,
    private val debounceMs: Long = 30_000L,
    private val maxConflictRetries: Int = 3,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
) {
    private val syncMutex = Mutex()
    private val debounceLock = Any()
    private var debounceJob: Job? = null
    private val dirtyGeneration = AtomicLong(0L)

    private val _state = MutableStateFlow<SyncUiState>(initialState())
    val state: StateFlow<SyncUiState> = _state.asStateFlow()

    suspend fun syncNow(trigger: SyncTrigger = SyncTrigger.MANUAL): Result<Unit> {
        return syncMutex.withLock {
            cancelPendingDebounce(currentCoroutineContext()[Job])
            currentCoroutineContext().ensureActive()
            if (!syncPreferences.enabled().get()) {
                _state.value = SyncUiState.Disconnected
                return@withLock Result.success(Unit)
            }
            val isExplicitTrigger = trigger == SyncTrigger.MANUAL || trigger == SyncTrigger.SIGN_IN
            if (!isExplicitTrigger && _state.value is SyncUiState.NeedsFirstSyncChoice) {
                return@withLock Result.success(Unit)
            }
            if (!isAllowedTrigger(trigger)) {
                return@withLock Result.success(Unit)
            }
            runSyncLocked()
        }
    }

    suspend fun resolveFirstSync(resolution: FirstSyncResolution): Result<Unit> {
        return syncMutex.withLock {
            cancelPendingDebounce(currentCoroutineContext()[Job])
            currentCoroutineContext().ensureActive()
            if (!syncPreferences.enabled().get()) {
                _state.value = SyncUiState.Disconnected
                return@withLock Result.failure(IllegalStateException("Sync is not enabled"))
            }
            runWithSyncState { observedDirtyGen ->
                when (resolution) {
                    FirstSyncResolution.USE_REMOTE -> applyRemoteDirectly(
                        createSafetyBackup = true,
                        observedDirtyGen = observedDirtyGen,
                    )
                    FirstSyncResolution.USE_LOCAL -> uploadLocalOverwrite(observedDirtyGen)
                    FirstSyncResolution.MERGE -> mergeAndSync(
                        base = null,
                        observedDirtyGen = observedDirtyGen,
                    )
                }
            }
        }
    }

    fun markLocalDirty() {
        synchronized(debounceLock) {
            if (!syncPreferences.enabled().get()) {
                return
            }
            val _ = dirtyGeneration.incrementAndGet()
            syncPreferences.hasPendingLocalChanges().set(true)

            _state.update { current ->
                when {
                    current is SyncUiState.Idle && !current.hasPendingChanges ->
                        current.copy(hasPendingChanges = true)
                    current is SyncUiState.Error && !current.hasPendingChanges ->
                        current.copy(hasPendingChanges = true)
                    else -> current
                }
            }

            if (!syncPreferences.autoSyncEnabled().get() || _state.value is SyncUiState.NeedsFirstSyncChoice) {
                return
            }

            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(debounceMs)
                val _ = syncNow(SyncTrigger.DEBOUNCED_EDIT)
            }
        }
    }

    suspend fun flushOnExit(timeoutMs: Long = 4_000L) {
        if (!syncPreferences.enabled().get() || !syncPreferences.hasPendingLocalChanges().get()) {
            return
        }
        cancelPendingDebounce(currentCoroutineContext()[Job])
        currentCoroutineContext().ensureActive()
        val _ = withTimeoutOrNull(timeoutMs) {
            val _ = syncNow(SyncTrigger.EXIT_FLUSH)
        }
    }

    suspend fun listCloudVersions(): Result<List<RemoteVersionInfo>> {
        if (!syncPreferences.enabled().get()) {
            return Result.failure(IllegalStateException("Sync is not enabled"))
        }
        return try {
            Result.success(storage.listHistory())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is AuthExpiredException) {
                synchronized(debounceLock) {
                    if (syncPreferences.enabled().get()) {
                        _state.update { current ->
                            if (current is SyncUiState.Disconnected) {
                                current
                            } else {
                                SyncUiState.Error(
                                    error = SyncError.AUTH_EXPIRED,
                                    message = e.message ?: "Authentication expired",
                                    hasPendingChanges = syncPreferences.hasPendingLocalChanges().get(),
                                )
                            }
                        }
                    }
                }
            }
            Result.failure(e)
        }
    }

    suspend fun restoreCloudVersion(versionId: String): Result<Unit> {
        return syncMutex.withLock {
            cancelPendingDebounce(currentCoroutineContext()[Job])
            currentCoroutineContext().ensureActive()
            if (!syncPreferences.enabled().get()) {
                _state.value = SyncUiState.Disconnected
                return@withLock Result.failure(IllegalStateException("Sync is not enabled"))
            }
            runWithSyncState { observedDirtyGen ->
                val versionBytes = storage.downloadVersion(versionId)
                val restored = codec.decode(versionBytes)
                val restoredSnapshot = restored.copy(
                    deviceId = syncPreferences.deviceId().get(),
                    createdAtEpochMs = clockEpochMs(),
                    appVersion = appVersion,
                )
                val uploadBytes = codec.encode(restoredSnapshot)

                safetyBackupHook.createSafetyBackup()
                syncRepository.applySnapshot(restoredSnapshot)
                // Local DB now differs from base.kbs; keep pending flag set if the follow-up upload fails.
                syncPreferences.hasPendingLocalChanges().set(true)

                val uploaded = uploadOverwriteWithRetries(uploadBytes)
                baseStore.saveAtomically(uploadBytes)
                finishSyncSuccess(
                    revisionId = uploaded.revisionId,
                    observedDirtyGen = observedDirtyGen,
                )
            }
        }
    }

    suspend fun forcePush(): Result<Unit> {
        return syncMutex.withLock {
            cancelPendingDebounce(currentCoroutineContext()[Job])
            currentCoroutineContext().ensureActive()
            if (!syncPreferences.enabled().get()) {
                _state.value = SyncUiState.Disconnected
                return@withLock Result.failure(IllegalStateException("Sync is not enabled"))
            }
            runWithSyncState { observedDirtyGen ->
                uploadLocalOverwrite(observedDirtyGen)
            }
        }
    }

    suspend fun forcePull(): Result<Unit> {
        return syncMutex.withLock {
            cancelPendingDebounce(currentCoroutineContext()[Job])
            currentCoroutineContext().ensureActive()
            if (!syncPreferences.enabled().get()) {
                _state.value = SyncUiState.Disconnected
                return@withLock Result.failure(IllegalStateException("Sync is not enabled"))
            }
            runWithSyncState { observedDirtyGen ->
                applyRemoteDirectly(
                    createSafetyBackup = true,
                    observedDirtyGen = observedDirtyGen,
                )
            }
        }
    }

    suspend fun onDisconnected() {
        syncMutex.withLock {
            val currentJob = currentCoroutineContext()[Job]
            synchronized(debounceLock) {
                syncPreferences.enabled().set(false)
                syncPreferences.connectedEmail().set("")
                syncPreferences.lastRemoteRevisionId().set("")
                syncPreferences.hasPendingLocalChanges().set(false)
                val pending = debounceJob
                if (pending != null && pending !== currentJob) {
                    pending.cancel()
                }
                debounceJob = null
                _state.value = SyncUiState.Disconnected
            }
            baseStore.clear()
        }
    }

    suspend fun onConnected(accountEmail: String?) {
        syncMutex.withLock {
            cancelPendingDebounce(currentCoroutineContext()[Job])
            currentCoroutineContext().ensureActive()
            syncPreferences.enabled().set(true)
            syncPreferences.connectedEmail().set(accountEmail.orEmpty())
            val _ = runSyncLocked()
        }
    }

    private suspend fun runSyncLocked(): Result<Unit> {
        return runWithSyncState { observedDirtyGen ->
            val baseBytes = baseStore.load()
            val base = if (baseBytes == null) {
                null
            } else {
                try {
                    codec.decode(baseBytes)
                } catch (_: CorruptedSnapshotException) {
                    baseStore.clear()
                    null
                } catch (_: UnsupportedSchemaVersionException) {
                    baseStore.clear()
                    null
                }
            }
            if (base == null) {
                runFirstSync(observedDirtyGen)
            } else {
                mergeAndSync(base = base, observedDirtyGen = observedDirtyGen)
            }
        }
    }

    private suspend fun runFirstSync(observedDirtyGen: Long) {
        val local = exportLocalSnapshot()
        val remoteSnapshot = storage.fetchLatest()
        val remote = remoteSnapshot?.let { codec.decode(it.bytes) }

        when {
            remote == null && local.isEmpty() -> {
                finishSyncSuccess(
                    revisionId = null,
                    observedDirtyGen = observedDirtyGen,
                )
            }
            local.isEmpty() && remote != null -> {
                if (dirtyGeneration.get() != observedDirtyGen) {
                    val latestLocal = exportLocalSnapshot()
                    if (!latestLocal.isEmpty()) {
                        _state.value = SyncUiState.NeedsFirstSyncChoice(
                            local = latestLocal.toSummary(),
                            remote = remote.toSummary(),
                        )
                        return
                    }
                }
                syncRepository.applySnapshot(remote)
                baseStore.saveAtomically(remoteSnapshot.bytes)
                finishSyncSuccess(
                    revisionId = remoteSnapshot.revisionId,
                    observedDirtyGen = observedDirtyGen,
                )
            }
            !local.isEmpty() && remote == null -> {
                val localBytes = codec.encode(local)
                val uploaded = try {
                    storage.uploadLatest(localBytes, expectedRevisionId = null)
                } catch (e: RemoteConflictException) {
                    val concurrentRemote = storage.fetchLatest() ?: throw e
                    val decodedConcurrent = codec.decode(concurrentRemote.bytes)
                    _state.value = SyncUiState.NeedsFirstSyncChoice(
                        local = local.toSummary(),
                        remote = decodedConcurrent.toSummary(),
                    )
                    return
                }
                baseStore.saveAtomically(localBytes)
                finishSyncSuccess(
                    revisionId = uploaded.revisionId,
                    observedDirtyGen = observedDirtyGen,
                )
            }
            else -> {
                _state.value = SyncUiState.NeedsFirstSyncChoice(
                    local = local.toSummary(),
                    remote = remote!!.toSummary(),
                )
            }
        }
    }

    private suspend fun mergeAndSync(
        base: SyncSnapshot?,
        observedDirtyGen: Long,
    ) {
        val deviceId = syncPreferences.deviceId().get()
        var currentDirtyGen = observedDirtyGen
        var local = exportLocalSnapshot()

        for (attempt in 0..maxConflictRetries) {
            val remoteSnapshot = storage.fetchLatest()
            if (dirtyGeneration.get() != currentDirtyGen) {
                currentDirtyGen = dirtyGeneration.get()
                local = exportLocalSnapshot()
            }

            if (remoteSnapshot == null) {
                if (dirtyGeneration.get() != currentDirtyGen) {
                    if (attempt < maxConflictRetries) {
                        currentDirtyGen = dirtyGeneration.get()
                        local = exportLocalSnapshot()
                        continue
                    }
                    throw IllegalStateException("Local data changed concurrently during sync")
                }
                val localBytes = codec.encode(local)
                val uploaded = try {
                    storage.uploadLatest(localBytes, expectedRevisionId = null)
                } catch (e: RemoteConflictException) {
                    if (attempt < maxConflictRetries) {
                        continue
                    }
                    throw e
                }
                baseStore.saveAtomically(localBytes)
                finishSyncSuccess(
                    revisionId = uploaded.revisionId,
                    observedDirtyGen = currentDirtyGen,
                )
                return
            }

            val remote = codec.decode(remoteSnapshot.bytes)
            val outcome = merger.merge(
                base = base,
                local = local,
                remote = remote,
                mergedDeviceId = deviceId,
                nowEpochMs = clockEpochMs(),
                appVersion = appVersion,
            )
            val mergedBytes = codec.encode(outcome.merged)

            if (outcome.needsRemoteUpload && dirtyGeneration.get() != currentDirtyGen) {
                if (attempt < maxConflictRetries) {
                    currentDirtyGen = dirtyGeneration.get()
                    local = exportLocalSnapshot()
                    continue
                }
                throw IllegalStateException("Local data changed concurrently during sync")
            }

            val finalRevisionId = if (outcome.needsRemoteUpload) {
                try {
                    storage.uploadLatest(
                        bytes = mergedBytes,
                        expectedRevisionId = remoteSnapshot.revisionId,
                    ).revisionId
                } catch (e: RemoteConflictException) {
                    if (attempt < maxConflictRetries) {
                        if (dirtyGeneration.get() != currentDirtyGen) {
                            currentDirtyGen = dirtyGeneration.get()
                            local = exportLocalSnapshot()
                        }
                        continue
                    }
                    throw e
                }
            } else {
                remoteSnapshot.revisionId
            }

            if (outcome.needsLocalApply) {
                if (dirtyGeneration.get() != currentDirtyGen) {
                    // Local data changed during network I/O; re-fetch and re-merge so newer local edits are never overwritten.
                    if (attempt < maxConflictRetries) {
                        currentDirtyGen = dirtyGeneration.get()
                        local = exportLocalSnapshot()
                        continue
                    }
                    throw IllegalStateException("Local data changed concurrently during sync")
                }
                if (outcome.hasLocalDestructiveChanges) {
                    safetyBackupHook.createSafetyBackup()
                    if (dirtyGeneration.get() != currentDirtyGen) {
                        if (attempt < maxConflictRetries) {
                            currentDirtyGen = dirtyGeneration.get()
                            local = exportLocalSnapshot()
                            continue
                        }
                        throw IllegalStateException("Local data changed concurrently during sync")
                    }
                }
                syncRepository.applySnapshot(outcome.merged)
            }

            baseStore.saveAtomically(mergedBytes)
            finishSyncSuccess(
                revisionId = finalRevisionId,
                observedDirtyGen = currentDirtyGen,
            )
            return
        }
    }

    private suspend fun applyRemoteDirectly(
        createSafetyBackup: Boolean,
        observedDirtyGen: Long,
    ) {
        val remoteSnapshot = storage.fetchLatest()
            ?: throw IllegalStateException("No remote snapshot available")
        val remote = codec.decode(remoteSnapshot.bytes)
        if (createSafetyBackup) {
            safetyBackupHook.createSafetyBackup()
        }
        syncRepository.applySnapshot(remote)
        baseStore.saveAtomically(remoteSnapshot.bytes)
        finishSyncSuccess(
            revisionId = remoteSnapshot.revisionId,
            observedDirtyGen = observedDirtyGen,
        )
    }

    private suspend fun uploadLocalOverwrite(observedDirtyGen: Long) {
        val local = exportLocalSnapshot()
        val localBytes = codec.encode(local)
        val uploaded = uploadOverwriteWithRetries(localBytes)
        baseStore.saveAtomically(localBytes)
        finishSyncSuccess(
            revisionId = uploaded.revisionId,
            observedDirtyGen = observedDirtyGen,
        )
    }

    private suspend fun uploadOverwriteWithRetries(bytes: ByteArray): RemoteRevision {
        for (attempt in 0..maxConflictRetries) {
            val remoteSnapshot = storage.fetchLatest()
            try {
                return storage.uploadLatest(
                    bytes = bytes,
                    expectedRevisionId = remoteSnapshot?.revisionId,
                )
            } catch (e: RemoteConflictException) {
                if (attempt >= maxConflictRetries) {
                    throw e
                }
            }
        }
        error("Unreachable")
    }

    private suspend fun exportLocalSnapshot(): SyncSnapshot {
        return syncRepository.exportSnapshot(
            deviceId = syncPreferences.deviceId().get(),
            createdAtEpochMs = clockEpochMs(),
            appVersion = appVersion,
        )
    }

    private fun finishSyncSuccess(
        revisionId: String?,
        observedDirtyGen: Long,
    ) {
        val syncedAt = clockEpochMs()
        syncPreferences.lastSyncAt().set(syncedAt)
        if (revisionId != null) {
            syncPreferences.lastRemoteRevisionId().set(revisionId)
        }
        synchronized(debounceLock) {
            val stillDirty = dirtyGeneration.get() != observedDirtyGen
            syncPreferences.hasPendingLocalChanges().set(stillDirty)
            _state.update { current ->
                if (current is SyncUiState.Disconnected) {
                    current
                } else {
                    SyncUiState.Idle(
                        lastSyncAtEpochMs = syncedAt,
                        hasPendingChanges = stillDirty,
                    )
                }
            }
        }
    }

    private suspend fun runWithSyncState(
        block: suspend (observedDirtyGen: Long) -> Unit,
    ): Result<Unit> {
        val previousState = _state.value
        val observedDirtyGen = dirtyGeneration.get()
        _state.value = SyncUiState.Syncing
        return try {
            block(observedDirtyGen)
            Result.success(Unit)
        } catch (e: CancellationException) {
            if (_state.value is SyncUiState.Syncing) {
                _state.value = when {
                    !syncPreferences.enabled().get() -> SyncUiState.Disconnected
                    previousState is SyncUiState.NeedsFirstSyncChoice -> previousState
                    previousState is SyncUiState.Error -> previousState.copy(
                        hasPendingChanges = syncPreferences.hasPendingLocalChanges().get(),
                    )
                    else -> SyncUiState.Idle(
                        lastSyncAtEpochMs = syncPreferences.lastSyncAt().get(),
                        hasPendingChanges = syncPreferences.hasPendingLocalChanges().get(),
                    )
                }
            }
            throw e
        } catch (e: Throwable) {
            val syncError = mapError(e)
            _state.value = SyncUiState.Error(
                error = syncError,
                message = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty(),
                hasPendingChanges = syncPreferences.hasPendingLocalChanges().get(),
            )
            Result.failure(e)
        }
    }

    private fun isAllowedTrigger(trigger: SyncTrigger): Boolean {
        return trigger == SyncTrigger.MANUAL ||
            trigger == SyncTrigger.SIGN_IN ||
            syncPreferences.autoSyncEnabled().get()
    }

    private fun cancelPendingDebounce(currentJob: Job?) {
        synchronized(debounceLock) {
            if (currentJob?.isActive == false) {
                return
            }
            val pending = debounceJob
            if (pending != null && pending !== currentJob) {
                pending.cancel()
            }
            debounceJob = null
        }
    }

    private fun initialState(): SyncUiState {
        return if (syncPreferences.enabled().get()) {
            SyncUiState.Idle(
                lastSyncAtEpochMs = syncPreferences.lastSyncAt().get(),
                hasPendingChanges = syncPreferences.hasPendingLocalChanges().get(),
            )
        } else {
            SyncUiState.Disconnected
        }
    }

    private fun mapError(throwable: Throwable): SyncError = when (throwable) {
        is AuthExpiredException -> SyncError.AUTH_EXPIRED
        is CorruptedSnapshotException -> SyncError.CORRUPTED_REMOTE
        is UnsupportedSchemaVersionException -> SyncError.UNSUPPORTED_SCHEMA
        is IOException -> SyncError.NETWORK_UNAVAILABLE
        else -> SyncError.UNKNOWN
    }

    private fun SyncSnapshot.toSummary(): SnapshotSummary = SnapshotSummary(
        favoriteCount = mangas.count { it.favorite },
        readChapterCount = mangas.sumOf { manga -> manga.chapters.count { it.read } },
        categoryCount = categories.size,
        updatedAtEpochMs = createdAtEpochMs,
    )
}
