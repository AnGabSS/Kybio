package mihon.desktop.ui.settings

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.core.sync.LocalBaseSnapshotStore
import mihon.core.sync.SafetyBackupHook
import mihon.core.sync.SnapshotSummary
import mihon.core.sync.SyncCoordinator
import mihon.core.sync.SyncError
import mihon.core.sync.SyncUiState
import mihon.core.sync.codec.SyncSnapshotCodec
import mihon.core.sync.merge.ThreeWaySyncMerger
import mihon.core.sync.storage.RemoteRevision
import mihon.core.sync.storage.RemoteSnapshot
import mihon.core.sync.storage.RemoteVersionInfo
import mihon.core.sync.storage.SyncStorage
import mihon.desktop.startBoundedExitFlush
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.repository.SyncRepository
import mihon.domain.sync.service.SyncPreferences
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.JvmPreferenceStore
import java.io.File
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CloudSyncBadgeVisibilityTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `disconnected and idle states hide top nav badge`() {
        syncBadgeModeFor(SyncUiState.Disconnected) shouldBe SyncBadgeMode.HIDDEN
        syncBadgeModeFor(
            SyncUiState.Idle(
                lastSyncAtEpochMs = 0L,
                hasPendingChanges = false,
            ),
        ) shouldBe SyncBadgeMode.HIDDEN
        syncBadgeModeFor(
            SyncUiState.Idle(
                lastSyncAtEpochMs = 1_700_000_000_000L,
                hasPendingChanges = true,
            ),
        ) shouldBe SyncBadgeMode.HIDDEN
    }

    @Test
    fun `syncing state shows syncing badge`() {
        syncBadgeModeFor(SyncUiState.Syncing) shouldBe SyncBadgeMode.SYNCING
    }

    @Test
    fun `error and first sync choice states show error badge`() {
        SyncError.entries.forEach { error ->
            syncBadgeModeFor(
                SyncUiState.Error(
                    error = error,
                    message = "failure",
                    hasPendingChanges = false,
                ),
            ) shouldBe SyncBadgeMode.ERROR
        }

        val summary = SnapshotSummary(
            favoriteCount = 3,
            readChapterCount = 12,
            categoryCount = 1,
            updatedAtEpochMs = 1_700_000_000_000L,
        )
        syncBadgeModeFor(
            SyncUiState.NeedsFirstSyncChoice(
                local = summary,
                remote = summary,
            ),
        ) shouldBe SyncBadgeMode.ERROR
    }

    @Test
    fun `flushOnExit returns within bounded timeout when cloud storage hangs`() = runBlocking<Unit> {
        val prefs = SyncPreferences(JvmPreferenceStore(File(tempDir.toFile(), "prefs.properties").toOkioPath()))
        prefs.enabled().set(true)
        prefs.autoSyncEnabled().set(true)

        val storageEntered = CompletableDeferred<Unit>()
        val hangingStorage = object : SyncStorage {
            override suspend fun fetchLatest(): RemoteSnapshot? {
                storageEntered.complete(Unit)
                awaitCancellation()
            }

            override suspend fun uploadLatest(bytes: ByteArray, expectedRevisionId: String?): RemoteRevision {
                awaitCancellation()
            }

            override suspend fun listHistory(): List<RemoteVersionInfo> = emptyList()

            override suspend fun downloadVersion(versionId: String): ByteArray = ByteArray(0)
        }

        val repository = object : SyncRepository {
            override suspend fun exportSnapshot(
                deviceId: String,
                createdAtEpochMs: Long,
                appVersion: String,
            ): SyncSnapshot = SyncSnapshot(
                deviceId = deviceId,
                createdAtEpochMs = createdAtEpochMs,
                appVersion = appVersion,
            )

            override suspend fun applySnapshot(snapshot: SyncSnapshot) = Unit
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordinator = SyncCoordinator(
                scope = scope,
                syncRepository = repository,
                codec = SyncSnapshotCodec(),
                merger = ThreeWaySyncMerger(),
                storage = hangingStorage,
                baseStore = LocalBaseSnapshotStore(File(tempDir.toFile(), "base.kbs")),
                syncPreferences = prefs,
                safetyBackupHook = SafetyBackupHook {},
                appVersion = "1.0.0",
            )
            coordinator.markLocalDirty()

            val startedAtMs = System.currentTimeMillis()
            withTimeout(2_000L) {
                coordinator.flushOnExit(timeoutMs = 150L)
            }
            val elapsedMs = System.currentTimeMillis() - startedAtMs

            storageEntered.isCompleted.shouldBeTrue()
            elapsedMs shouldBeLessThan 1_500L
            prefs.hasPendingLocalChanges().get().shouldBeTrue()
            coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disconnectCloudSync still clears coordinator state when oauth disconnect fails`() = runBlocking<Unit> {
        val coordinatorDisconnected = AtomicBoolean(false)

        val failure = runCatching {
            disconnectCloudSync(
                disconnectOAuth = { error("revoke failed") },
                onCoordinatorDisconnected = { coordinatorDisconnected.set(true) },
            )
        }

        failure.isFailure.shouldBeTrue()
        coordinatorDisconnected.get().shouldBeTrue()
    }

    @Test
    fun `startBoundedExitFlush ignores duplicate close requests and orders flush close and exit`() = runBlocking<Unit> {
        val isClosing = AtomicBoolean(false)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val flushCount = AtomicInteger(0)
        val flushGate = CompletableDeferred<Unit>()

        val firstJob = startBoundedExitFlush(
            isClosing = isClosing,
            onBeforeFlush = { events += "before" },
            flush = {
                flushCount.incrementAndGet()
                events += "flush"
                flushGate.await()
            },
            closeContainer = { events += "close" },
            exitApp = { events += "exit" },
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Default,
        )
        val secondJob = startBoundedExitFlush(
            isClosing = isClosing,
            onBeforeFlush = { events += "before-2" },
            flush = {
                flushCount.incrementAndGet()
                events += "flush-2"
            },
            closeContainer = { events += "close-2" },
            exitApp = { events += "exit-2" },
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Default,
        )

        firstJob.shouldNotBeNull()
        secondJob.shouldBeNull()

        flushGate.complete(Unit)
        withTimeout(2_000L) {
            firstJob.join()
        }

        flushCount.get() shouldBe 1
        events shouldContainExactly listOf("before", "flush", "close", "exit")
    }

    @Test
    fun `formatSyncFailure uses localized syncErrorMessage for SyncUiState Error and falls back cleanly`() {
        val errorState = SyncUiState.Error(
            error = SyncError.NETWORK_UNAVAILABLE,
            message = "Unable to resolve host",
            hasPendingChanges = true,
        )
        formatSyncFailure(
            syncState = errorState,
            error = RuntimeException("raw"),
            fallbackPrefix = "Falha ao sincronizar",
        ) shouldBe syncErrorMessage(SyncError.NETWORK_UNAVAILABLE, "Unable to resolve host")

        formatSyncFailure(
            syncState = SyncUiState.Disconnected,
            error = IllegalStateException("   "),
            fallbackPrefix = "Falha ao sincronizar",
        ) shouldBe "Falha ao sincronizar: IllegalStateException"
    }
}
