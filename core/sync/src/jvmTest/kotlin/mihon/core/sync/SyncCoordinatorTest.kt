package mihon.core.sync

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.core.sync.codec.SyncSnapshotCodec
import mihon.core.sync.merge.ThreeWaySyncMerger
import mihon.core.sync.storage.AuthExpiredException
import mihon.core.sync.storage.RemoteConflictException
import mihon.core.sync.storage.RemoteRevision
import mihon.core.sync.storage.RemoteSnapshot
import mihon.core.sync.storage.RemoteVersionInfo
import mihon.core.sync.storage.SyncStorage
import mihon.domain.sync.model.SyncCategory
import mihon.domain.sync.model.SyncChapter
import mihon.domain.sync.model.SyncHistory
import mihon.domain.sync.model.SyncManga
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.repository.SyncRepository
import mihon.domain.sync.service.SyncPreferences
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.JvmPreferenceStore
import java.io.File
import java.io.IOException
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorTest {

    @TempDir
    lateinit var tempDir: Path

    private val codec = SyncSnapshotCodec()
    private val merger = ThreeWaySyncMerger()

    @Test
    fun `first sync with both empty does not upload and marks idle`() = runTest {
        val harness = createHarness(scope = backgroundScope)
        harness.syncPreferences.enabled().set(true)

        val result = harness.coordinator.syncNow(SyncTrigger.MANUAL)

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 0
        harness.repository.appliedSnapshots.size shouldBe 0
        harness.baseFile.exists().shouldBeFalse()
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `first sync with empty local and non-empty remote applies remote directly and writes base kbs`() = runTest {
        val remote = sampleSnapshot(
            deviceId = "remote-device",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/remote", readChapterUrl = "/ch/1")),
        )
        val harness = createHarness(scope = backgroundScope)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(codec.encode(remote), revisionId = "rev-1", modifiedAtEpochMs = 1_700_000_001_000L)

        val result = harness.coordinator.syncNow(SyncTrigger.SIGN_IN)

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 0
        harness.repository.currentSnapshot shouldBe remote
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe remote
        harness.syncPreferences.lastRemoteRevisionId().get() shouldBe "rev-1"
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeFalse()
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `first sync with non-empty local and empty remote uploads local directly and writes base kbs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local-device",
            createdAtEpochMs = 1_700_000_002_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)

        val result = harness.coordinator.syncNow(SyncTrigger.SIGN_IN)

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 1
        harness.repository.appliedSnapshots.size shouldBe 0
        val uploaded = harness.storage.latestSnapshot.shouldNotBeNull().bytes.let(codec::decode)
        uploaded.mangas shouldBe local.mangas
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe uploaded
        harness.syncPreferences.lastRemoteRevisionId().get() shouldBe "rev-1"
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeFalse()
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `first sync with both non-empty emits NeedsFirstSyncChoice without mutating local or remote`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local-device",
            createdAtEpochMs = 1_700_000_002_000L,
            categories = listOf(SyncCategory(name = "LocalCat")),
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote-device",
            createdAtEpochMs = 1_700_000_005_000L,
            categories = listOf(SyncCategory(name = "RemoteA"), SyncCategory(name = "RemoteB")),
            mangas = listOf(
                favoriteManga(url = "/manga/r1", readChapterUrl = "/ch/1"),
                favoriteManga(url = "/manga/r2", readChapterUrl = "/ch/2"),
            ),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(
            codec.encode(remote),
            revisionId = "rev-remote",
            modifiedAtEpochMs = 1_700_000_005_000L,
        )

        val result = harness.coordinator.syncNow(SyncTrigger.SIGN_IN)

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 0
        harness.repository.appliedSnapshots.size shouldBe 0
        harness.baseFile.exists().shouldBeFalse()
        harness.safetyBackupEvents.size shouldBe 0

        val choiceState = harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.NeedsFirstSyncChoice>()
        choiceState.local shouldBe SnapshotSummary(
            favoriteCount = 1,
            readChapterCount = 1,
            categoryCount = 1,
            updatedAtEpochMs = harness.nowEpochMs,
        )
        choiceState.remote shouldBe SnapshotSummary(
            favoriteCount = 2,
            readChapterCount = 2,
            categoryCount = 2,
            updatedAtEpochMs = 1_700_000_005_000L,
        )
    }

    @Test
    fun `resolveFirstSync USE_REMOTE triggers SafetyBackupHook before applying remote and saves base kbs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local-device",
            createdAtEpochMs = 1_700_000_002_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote-device",
            createdAtEpochMs = 1_700_000_005_000L,
            mangas = listOf(favoriteManga(url = "/manga/remote", readChapterUrl = "/ch/2")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(
            codec.encode(remote),
            revisionId = "rev-remote",
            modifiedAtEpochMs = 1_700_000_005_000L,
        )

        val result = harness.coordinator.resolveFirstSync(FirstSyncResolution.USE_REMOTE)

        result.isSuccess.shouldBeTrue()
        harness.events shouldContainExactly listOf("safety_backup", "apply_snapshot")
        harness.repository.currentSnapshot shouldBe remote
        harness.storage.uploadCalls shouldBe 0
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe remote
        harness.syncPreferences.lastRemoteRevisionId().get() shouldBe "rev-remote"
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `resolveFirstSync MERGE merges both, uploads, applies, and saves base kbs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local-device",
            createdAtEpochMs = 1_700_000_002_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote-device",
            createdAtEpochMs = 1_700_000_005_000L,
            mangas = listOf(favoriteManga(url = "/manga/remote", readChapterUrl = "/ch/2")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(
            codec.encode(remote),
            revisionId = "rev-remote",
            modifiedAtEpochMs = 1_700_000_005_000L,
        )

        val result = harness.coordinator.resolveFirstSync(FirstSyncResolution.MERGE)

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 1
        harness.repository.appliedSnapshots.size shouldBe 1

        val mergedUrls = harness.repository.currentSnapshot.mangas.map { it.url }
        mergedUrls shouldContainExactly listOf("/manga/local", "/manga/remote")

        val uploaded = harness.storage.latestSnapshot.shouldNotBeNull().bytes.let(codec::decode)
        uploaded.mangas.map { it.url } shouldContainExactly listOf("/manga/local", "/manga/remote")
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe uploaded
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `resolveFirstSync USE_LOCAL uploads local and saves base kbs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local-device",
            createdAtEpochMs = 1_700_000_002_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote-device",
            createdAtEpochMs = 1_700_000_005_000L,
            mangas = listOf(favoriteManga(url = "/manga/remote", readChapterUrl = "/ch/2")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(
            codec.encode(remote),
            revisionId = "rev-remote",
            modifiedAtEpochMs = 1_700_000_005_000L,
        )

        val result = harness.coordinator.resolveFirstSync(FirstSyncResolution.USE_LOCAL)

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 1
        harness.repository.appliedSnapshots.size shouldBe 0
        val uploaded = harness.storage.latestSnapshot.shouldNotBeNull().bytes.let(codec::decode)
        uploaded.mangas.map { it.url } shouldContainExactly listOf("/manga/local")
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe uploaded
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `upload RemoteConflictException retries up to 3 times by re-downloading and re-merging`() =
        runTest {
            val base = sampleSnapshot(
                deviceId = "base",
                createdAtEpochMs = 1_700_000_000_000L,
                mangas = listOf(
                    SyncManga(
                        sourceId = 1L,
                        url = "/manga/shared",
                        title = "Shared",
                        favorite = true,
                        chapters = listOf(
                            SyncChapter(url = "/ch/1", read = false),
                            SyncChapter(url = "/ch/2", read = false),
                            SyncChapter(url = "/ch/3", read = false),
                        ),
                    ),
                ),
            )
            val local = base.copy(
                createdAtEpochMs = 1_700_000_010_000L,
                mangas = listOf(
                    base.mangas.single().copy(
                        chapters = listOf(
                            SyncChapter(url = "/ch/1", read = true, lastPageRead = 20),
                            SyncChapter(url = "/ch/2", read = false),
                            SyncChapter(url = "/ch/3", read = false),
                        ),
                        history = listOf(SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 1_700_000_010_000L)),
                    ),
                ),
            )
            val remoteV1 = base.copy(
                createdAtEpochMs = 1_700_000_005_000L,
                mangas = listOf(
                    base.mangas.single().copy(
                        chapters = listOf(
                            SyncChapter(url = "/ch/1", read = false),
                            SyncChapter(url = "/ch/2", read = true, lastPageRead = 15),
                            SyncChapter(url = "/ch/3", read = false),
                        ),
                        history = listOf(SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 1_700_000_005_000L)),
                    ),
                ),
            )
            val remoteV2 = base.copy(
                createdAtEpochMs = 1_700_000_020_000L,
                mangas = listOf(
                    base.mangas.single().copy(
                        chapters = listOf(
                            SyncChapter(url = "/ch/1", read = false),
                            SyncChapter(url = "/ch/2", read = true, lastPageRead = 15),
                            SyncChapter(url = "/ch/3", read = true, lastPageRead = 30),
                        ),
                        history = listOf(
                            SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 1_700_000_005_000L),
                            SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 1_700_000_020_000L),
                        ),
                    ),
                ),
            )

            val harness = createHarness(scope = backgroundScope, initialLocal = local)
            harness.syncPreferences.enabled().set(true)
            harness.baseStore.saveAtomically(codec.encode(base))
            harness.storage.setLatest(
                codec.encode(remoteV1),
                revisionId = "rev-1",
                modifiedAtEpochMs = 1_700_000_005_000L,
            )
            harness.storage.onUploadAttempt = { attempt ->
                if (attempt <= 2) {
                    // Simulate another device pushing rev-2 / rev-3 concurrently before our upload commits.
                    harness.storage.setLatest(
                        codec.encode(remoteV2),
                        revisionId = "rev-${attempt + 1}",
                        modifiedAtEpochMs = 1_700_000_020_000L + attempt,
                    )
                    throw RemoteConflictException("Conflict on attempt $attempt")
                }
            }

            val result = harness.coordinator.syncNow(SyncTrigger.MANUAL)

            result.isSuccess.shouldBeTrue()
            harness.storage.uploadCalls shouldBe 3
            val mergedChapters = harness.repository.currentSnapshot.mangas.single().chapters.associateBy { it.url }
            mergedChapters["/ch/1"]?.read shouldBe true
            mergedChapters["/ch/2"]?.read shouldBe true
            mergedChapters["/ch/3"]?.read shouldBe true
            val uploadedChapters = harness.storage.latestSnapshot.shouldNotBeNull().bytes
                .let(codec::decode)
                .mangas.single().chapters.associateBy { it.url }
            uploadedChapters["/ch/1"]?.read shouldBe true
            uploadedChapters["/ch/2"]?.read shouldBe true
            uploadedChapters["/ch/3"]?.read shouldBe true
            harness.baseStore.load().shouldNotBeNull().let(codec::decode)
                .mangas.single().chapters.all { it.read }.shouldBeTrue()
        }

    @Test
    fun `AuthExpiredException transitions to Error AUTH_EXPIRED and keeps hasPendingLocalChanges true`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/1", readChapterUrl = "/ch/1")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.syncPreferences.hasPendingLocalChanges().set(true)
        harness.storage.fetchFailure = AuthExpiredException("Refresh token revoked")

        val result = harness.coordinator.syncNow(SyncTrigger.MANUAL)

        result.isFailure.shouldBeTrue()
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeTrue()
        val errorState = harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Error>()
        errorState.error shouldBe SyncError.AUTH_EXPIRED
        errorState.hasPendingChanges.shouldBeTrue()
    }

    @Test
    fun `corrupted and unsupported remote snapshots fail without mutating DB, base kbs, or remote`() =
        runTest {
            val base = sampleSnapshot(
                deviceId = "base",
                createdAtEpochMs = 1_700_000_000_000L,
                mangas = listOf(favoriteManga(url = "/manga/safe", readChapterUrl = "/ch/1")),
            )
            val baseBytes = codec.encode(base)
            val harness = createHarness(scope = backgroundScope, initialLocal = base)
            harness.syncPreferences.enabled().set(true)
            harness.baseStore.saveAtomically(baseBytes)

            val corruptedBytes = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
            harness.storage.setLatest(
                corruptedBytes,
                revisionId = "rev-corrupt",
                modifiedAtEpochMs = 1_700_000_001_000L,
            )

            val corruptResult = harness.coordinator.syncNow(SyncTrigger.MANUAL)
            corruptResult.isFailure.shouldBeTrue()
            harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Error>().error shouldBe
                SyncError.CORRUPTED_REMOTE
            harness.repository.appliedSnapshots.size shouldBe 0
            harness.storage.uploadCalls shouldBe 0
            harness.baseStore.load() shouldBe baseBytes
            harness.storage.latestSnapshot?.bytes shouldBe corruptedBytes

            val futureSchemaBytes = codec.encode(base).copyOf().apply { this[4] = 99.toByte() }
            harness.storage.setLatest(
                futureSchemaBytes,
                revisionId = "rev-future",
                modifiedAtEpochMs = 1_700_000_002_000L,
            )

            val schemaResult = harness.coordinator.syncNow(SyncTrigger.MANUAL)
            schemaResult.isFailure.shouldBeTrue()
            harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Error>().error shouldBe
                SyncError.UNSUPPORTED_SCHEMA
            harness.repository.appliedSnapshots.size shouldBe 0
            harness.storage.uploadCalls shouldBe 0
            harness.baseStore.load() shouldBe baseBytes
            harness.storage.latestSnapshot?.bytes shouldBe futureSchemaBytes
        }

    @Test
    fun `failed upload never updates local base kbs`() = runTest {
        val base = sampleSnapshot(
            deviceId = "base",
            createdAtEpochMs = 1_700_000_000_000L,
            mangas = listOf(favoriteManga(url = "/manga/old", readChapterUrl = "/ch/1")),
        )
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_010_000L,
            mangas = listOf(
                favoriteManga(url = "/manga/old", readChapterUrl = "/ch/1"),
                favoriteManga(url = "/manga/new", readChapterUrl = "/ch/2"),
            ),
        )
        val baseBytes = codec.encode(base)
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.syncPreferences.hasPendingLocalChanges().set(true)
        harness.baseStore.saveAtomically(baseBytes)
        harness.storage.setLatest(baseBytes, revisionId = "rev-1", modifiedAtEpochMs = 1_700_000_000_000L)
        harness.storage.onUploadAttempt = { throw IOException("Network dropped mid-upload") }

        val result = harness.coordinator.syncNow(SyncTrigger.MANUAL)

        result.isFailure.shouldBeTrue()
        harness.baseStore.load() shouldBe baseBytes
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeTrue()
        val errorState = harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Error>()
        errorState.error shouldBe SyncError.NETWORK_UNAVAILABLE
        errorState.hasPendingChanges.shouldBeTrue()
    }

    @Test
    fun `destructive 3-way merge invokes SafetyBackupHook before applySnapshot`() = runTest {
        val base = sampleSnapshot(
            deviceId = "base",
            createdAtEpochMs = 1_700_000_000_000L,
            mangas = listOf(favoriteManga(url = "/manga/to-unfavorite", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote",
            createdAtEpochMs = 1_700_000_010_000L,
            mangas = listOf(
                base.mangas.single().copy(favorite = false),
            ),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = base)
        harness.syncPreferences.enabled().set(true)
        harness.baseStore.saveAtomically(codec.encode(base))
        harness.storage.setLatest(codec.encode(remote), revisionId = "rev-2", modifiedAtEpochMs = 1_700_000_010_000L)

        val result = harness.coordinator.syncNow(SyncTrigger.MANUAL)

        result.isSuccess.shouldBeTrue()
        harness.events shouldContainExactly listOf("safety_backup", "apply_snapshot")
        harness.repository.currentSnapshot.mangas.single().favorite.shouldBeFalse()
    }

    @Test
    fun `markLocalDirty debounces multiple rapid edits into a single sync after debounceMs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/1", readChapterUrl = "/ch/1")),
        )
        val uploadDone = CompletableDeferred<Unit>()
        val harness = createHarness(
            scope = backgroundScope,
            initialLocal = local,
            debounceMs = 30_000L,
        )
        harness.syncPreferences.enabled().set(true)
        harness.syncPreferences.autoSyncEnabled().set(true)
        harness.storage.onUploadSucceeded = { uploadDone.complete(Unit) }

        harness.coordinator.markLocalDirty()
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeTrue()
        advanceTimeBy(15_000L)
        runCurrent()
        harness.storage.uploadCalls shouldBe 0

        harness.coordinator.markLocalDirty()
        advanceTimeBy(15_000L)
        runCurrent()
        harness.storage.uploadCalls shouldBe 0

        harness.coordinator.markLocalDirty()
        advanceTimeBy(29_999L)
        runCurrent()
        harness.storage.uploadCalls shouldBe 0

        advanceTimeBy(1L)
        runCurrent()
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                uploadDone.await()
                harness.coordinator.state.first { it is SyncUiState.Idle && !it.hasPendingChanges }
            }
        }

        harness.storage.uploadCalls shouldBe 1
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeFalse()
    }

    @Test
    fun `restoreCloudVersion backs up, applies snapshot, uploads as latest, and updates base kbs`() =
        runTest {
            val currentLocal = sampleSnapshot(
                deviceId = "local",
                createdAtEpochMs = 1_700_000_010_000L,
                mangas = listOf(favoriteManga(url = "/manga/current", readChapterUrl = "/ch/2")),
            )
            val olderVersion = sampleSnapshot(
                deviceId = "other-device",
                createdAtEpochMs = 1_700_000_001_000L,
                mangas = listOf(favoriteManga(url = "/manga/restored", readChapterUrl = "/ch/1")),
            )
            val harness = createHarness(scope = backgroundScope, initialLocal = currentLocal)
            harness.syncPreferences.enabled().set(true)
            harness.baseStore.saveAtomically(codec.encode(currentLocal))
            harness.storage.setLatest(
                codec.encode(currentLocal),
                revisionId = "rev-current",
                modifiedAtEpochMs = 1_700_000_010_000L,
            )
            harness.storage.putVersion("hist-1", codec.encode(olderVersion))

            val result = harness.coordinator.restoreCloudVersion("hist-1")

            result.isSuccess.shouldBeTrue()
            harness.events shouldContainExactly listOf("safety_backup", "apply_snapshot", "upload_latest")
            harness.repository.currentSnapshot.mangas.map { it.url } shouldContainExactly listOf("/manga/restored")
            val uploaded = harness.storage.latestSnapshot.shouldNotBeNull().bytes.let(codec::decode)
            uploaded.mangas.map { it.url } shouldContainExactly listOf("/manga/restored")
            harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe uploaded
            harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
        }

    @Test
    fun `flushOnExit respects timeoutMs when storage hangs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/1", readChapterUrl = "/ch/1")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.syncPreferences.hasPendingLocalChanges().set(true)
        harness.storage.hangOnFetch = true

        harness.coordinator.flushOnExit(timeoutMs = 4_000L)

        harness.baseFile.exists().shouldBeFalse()
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeTrue()
        val state = harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
        state.hasPendingChanges.shouldBeTrue()
    }

    @Test
    fun `exhausting conflict retries fails without mutating local DB or base kbs`() = runTest {
        val base = sampleSnapshot(
            deviceId = "base",
            createdAtEpochMs = 1_700_000_000_000L,
            mangas = listOf(favoriteManga(url = "/manga/base", readChapterUrl = "/ch/1")),
        )
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_010_000L,
            mangas = listOf(
                favoriteManga(url = "/manga/base", readChapterUrl = "/ch/1"),
                favoriteManga(url = "/manga/local-new", readChapterUrl = "/ch/2"),
            ),
        )
        val baseBytes = codec.encode(base)
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.baseStore.saveAtomically(baseBytes)
        harness.storage.setLatest(baseBytes, revisionId = "rev-1", modifiedAtEpochMs = 1_700_000_000_000L)
        harness.storage.onUploadAttempt = { attempt ->
            throw RemoteConflictException("Persistent conflict $attempt")
        }

        val result = harness.coordinator.syncNow(SyncTrigger.MANUAL)

        result.isFailure.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 4
        harness.repository.appliedSnapshots.size shouldBe 0
        harness.baseStore.load() shouldBe baseBytes
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Error>().error shouldBe SyncError.UNKNOWN
    }

    @Test
    fun `forcePush overwrites remote and updates base kbs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote",
            createdAtEpochMs = 1_700_000_002_000L,
            mangas = listOf(favoriteManga(url = "/manga/remote", readChapterUrl = "/ch/2")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(codec.encode(remote), revisionId = "rev-9", modifiedAtEpochMs = 1_700_000_002_000L)

        val result = harness.coordinator.forcePush()

        result.isSuccess.shouldBeTrue()
        harness.storage.uploadCalls shouldBe 1
        val uploaded = harness.storage.latestSnapshot.shouldNotBeNull().bytes.let(codec::decode)
        uploaded.mangas.map { it.url } shouldContainExactly listOf("/manga/local")
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe uploaded
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Idle>()
    }

    @Test
    fun `forcePull invokes SafetyBackupHook before applying remote and saves base kbs`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val remote = sampleSnapshot(
            deviceId = "remote",
            createdAtEpochMs = 1_700_000_002_000L,
            mangas = listOf(favoriteManga(url = "/manga/remote", readChapterUrl = "/ch/2")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.syncPreferences.enabled().set(true)
        harness.storage.setLatest(codec.encode(remote), revisionId = "rev-9", modifiedAtEpochMs = 1_700_000_002_000L)

        val result = harness.coordinator.forcePull()

        result.isSuccess.shouldBeTrue()
        harness.events shouldContainExactly listOf("safety_backup", "apply_snapshot")
        harness.repository.currentSnapshot shouldBe remote
        harness.baseStore.load().shouldNotBeNull().let(codec::decode) shouldBe remote
    }

    @Test
    fun `onDisconnected clears base store, resets preferences, and emits Disconnected`() = runTest {
        val local = sampleSnapshot(
            deviceId = "local",
            createdAtEpochMs = 1_700_000_001_000L,
            mangas = listOf(favoriteManga(url = "/manga/local", readChapterUrl = "/ch/1")),
        )
        val harness = createHarness(scope = backgroundScope, initialLocal = local)
        harness.coordinator.onConnected("reader@example.com")
        harness.baseFile.exists().shouldBeTrue()
        harness.syncPreferences.enabled().get().shouldBeTrue()
        harness.syncPreferences.connectedEmail().get() shouldBe "reader@example.com"

        harness.coordinator.onDisconnected()

        harness.baseStore.load().shouldBeNull()
        harness.syncPreferences.enabled().get().shouldBeFalse()
        harness.syncPreferences.connectedEmail().get() shouldBe ""
        harness.syncPreferences.lastRemoteRevisionId().get() shouldBe ""
        harness.syncPreferences.hasPendingLocalChanges().get().shouldBeFalse()
        harness.coordinator.state.value shouldBe SyncUiState.Disconnected
    }

    @Test
    fun `listCloudVersions returns remote history and maps AuthExpiredException to AUTH_EXPIRED`() = runTest {
        val harness = createHarness(scope = backgroundScope)
        harness.syncPreferences.enabled().set(true)
        harness.storage.putVersion("v-1", byteArrayOf(1, 2, 3))
        harness.storage.putVersion("v-2", byteArrayOf(4, 5, 6, 7))

        val versions = harness.coordinator.listCloudVersions().getOrThrow()
        versions.map { it.versionId } shouldContainExactly listOf("v-1", "v-2")

        harness.storage.listHistoryFailure = AuthExpiredException("Expired while listing")
        val failed = harness.coordinator.listCloudVersions()
        failed.isFailure.shouldBeTrue()
        harness.coordinator.state.value.shouldBeInstanceOf<SyncUiState.Error>().error shouldBe SyncError.AUTH_EXPIRED
    }

    @Test
    fun `LocalBaseSnapshotStore saves atomically without leaving temp file behind`() = runTest {
        val baseFile = tempDir.resolve("atomic/base.kbs").toFile()
        val store = LocalBaseSnapshotStore(baseFile)
        val firstPayload = byteArrayOf(1, 2, 3, 4)
        val secondPayload = byteArrayOf(9, 8, 7, 6, 5)

        store.load().shouldBeNull()
        store.saveAtomically(firstPayload)
        store.load() shouldBe firstPayload
        File(baseFile.parentFile, "${baseFile.name}.tmp").exists().shouldBeFalse()

        store.saveAtomically(secondPayload)
        store.load() shouldBe secondPayload
        File(baseFile.parentFile, "${baseFile.name}.tmp").exists().shouldBeFalse()

        store.clear()
        store.load().shouldBeNull()
    }

    private fun createHarness(
        scope: CoroutineScope,
        initialLocal: SyncSnapshot = sampleSnapshot(deviceId = "empty", createdAtEpochMs = 1_700_000_000_000L),
        debounceMs: Long = 30_000L,
    ): TestHarness {
        val events = mutableListOf<String>()
        val repository = FakeSyncRepository(initialLocal, events)
        val storage = FakeSyncStorage(events)
        val baseFile = tempDir.resolve("base.kbs").toFile()
        val baseStore = LocalBaseSnapshotStore(baseFile)
        val prefStore = JvmPreferenceStore(tempDir.resolve("prefs.json").toOkioPath())
        val syncPreferences = SyncPreferences(prefStore)
        val safetyBackupEvents = mutableListOf<Long>()
        val nowEpochMs = 1_700_000_100_000L
        val safetyHook = SafetyBackupHook {
            events += "safety_backup"
            safetyBackupEvents += nowEpochMs
        }
        val coordinator = SyncCoordinator(
            scope = scope,
            syncRepository = repository,
            codec = codec,
            merger = merger,
            storage = storage,
            baseStore = baseStore,
            syncPreferences = syncPreferences,
            safetyBackupHook = safetyHook,
            appVersion = "0.21.3",
            debounceMs = debounceMs,
            maxConflictRetries = 3,
            clockEpochMs = { nowEpochMs },
        )
        return TestHarness(
            coordinator = coordinator,
            repository = repository,
            storage = storage,
            baseFile = baseFile,
            baseStore = baseStore,
            syncPreferences = syncPreferences,
            events = events,
            safetyBackupEvents = safetyBackupEvents,
            nowEpochMs = nowEpochMs,
        )
    }

    private data class TestHarness(
        val coordinator: SyncCoordinator,
        val repository: FakeSyncRepository,
        val storage: FakeSyncStorage,
        val baseFile: File,
        val baseStore: LocalBaseSnapshotStore,
        val syncPreferences: SyncPreferences,
        val events: MutableList<String>,
        val safetyBackupEvents: MutableList<Long>,
        val nowEpochMs: Long,
    )

    private class FakeSyncRepository(
        var currentSnapshot: SyncSnapshot,
        private val events: MutableList<String>,
    ) : SyncRepository {
        val appliedSnapshots = mutableListOf<SyncSnapshot>()

        override suspend fun exportSnapshot(
            deviceId: String,
            createdAtEpochMs: Long,
            appVersion: String,
        ): SyncSnapshot = currentSnapshot.copy(
            deviceId = deviceId,
            createdAtEpochMs = createdAtEpochMs,
            appVersion = appVersion,
        )

        override suspend fun applySnapshot(snapshot: SyncSnapshot) {
            events += "apply_snapshot"
            appliedSnapshots += snapshot
            currentSnapshot = snapshot
        }
    }

    private class FakeSyncStorage(
        private val events: MutableList<String>,
    ) : SyncStorage {
        var latestSnapshot: RemoteSnapshot? = null
            private set
        private val versions = linkedMapOf<String, ByteArray>()
        private var revisionCounter = 0
        var uploadCalls = 0
            private set
        var fetchFailure: Throwable? = null
        var listHistoryFailure: Throwable? = null
        var hangOnFetch: Boolean = false
        var onUploadAttempt: ((attempt: Int) -> Unit)? = null
        var onUploadSucceeded: (() -> Unit)? = null

        fun setLatest(bytes: ByteArray, revisionId: String, modifiedAtEpochMs: Long) {
            latestSnapshot = RemoteSnapshot(
                bytes = bytes.copyOf(),
                revisionId = revisionId,
                modifiedAtEpochMs = modifiedAtEpochMs,
            )
        }

        fun putVersion(versionId: String, bytes: ByteArray) {
            versions[versionId] = bytes.copyOf()
        }

        override suspend fun fetchLatest(): RemoteSnapshot? {
            if (hangOnFetch) {
                awaitCancellation()
            }
            fetchFailure?.let { throw it }
            return latestSnapshot
        }

        override suspend fun uploadLatest(bytes: ByteArray, expectedRevisionId: String?): RemoteRevision {
            uploadCalls++
            onUploadAttempt?.invoke(uploadCalls)
            val currentRevisionId = latestSnapshot?.revisionId
            if (currentRevisionId != expectedRevisionId) {
                throw RemoteConflictException(
                    "Expected revision $expectedRevisionId but found $currentRevisionId",
                )
            }
            events += "upload_latest"
            revisionCounter++
            val newRevision = "rev-$revisionCounter"
            val modifiedAt = 1_700_000_200_000L + revisionCounter
            latestSnapshot = RemoteSnapshot(
                bytes = bytes.copyOf(),
                revisionId = newRevision,
                modifiedAtEpochMs = modifiedAt,
            )
            onUploadSucceeded?.invoke()
            return RemoteRevision(revisionId = newRevision, modifiedAtEpochMs = modifiedAt)
        }

        override suspend fun listHistory(): List<RemoteVersionInfo> {
            listHistoryFailure?.let { throw it }
            return versions.entries.map { (id, bytes) ->
                RemoteVersionInfo(
                    versionId = id,
                    fileName = "$id.kbs",
                    modifiedAtEpochMs = 1_700_000_000_000L,
                    sizeBytes = bytes.size.toLong(),
                )
            }
        }

        override suspend fun downloadVersion(versionId: String): ByteArray {
            return versions[versionId]?.copyOf() ?: error("Unknown version $versionId")
        }
    }

    private fun sampleSnapshot(
        deviceId: String,
        createdAtEpochMs: Long,
        categories: List<SyncCategory> = emptyList(),
        mangas: List<SyncManga> = emptyList(),
    ) = SyncSnapshot(
        deviceId = deviceId,
        createdAtEpochMs = createdAtEpochMs,
        appVersion = "0.21.3",
        categories = categories,
        mangas = mangas,
    )

    private fun favoriteManga(
        url: String,
        readChapterUrl: String,
    ) = SyncManga(
        sourceId = 1L,
        url = url,
        title = url,
        favorite = true,
        chapters = listOf(
            SyncChapter(url = readChapterUrl, name = "Chapter 1", read = true, lastPageRead = 10),
        ),
        history = listOf(
            SyncHistory(chapterUrl = readChapterUrl, readAtEpochMs = 1_700_000_000_000L),
        ),
    )
}
