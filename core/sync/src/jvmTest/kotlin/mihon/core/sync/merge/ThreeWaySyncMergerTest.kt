package mihon.core.sync.merge

import io.kotest.matchers.shouldBe
import mihon.domain.sync.model.SyncCategory
import mihon.domain.sync.model.SyncChapter
import mihon.domain.sync.model.SyncExtensionStore
import mihon.domain.sync.model.SyncHistory
import mihon.domain.sync.model.SyncManga
import mihon.domain.sync.model.SyncSharedPreferences
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.model.SyncTrack
import org.junit.jupiter.api.Test

class ThreeWaySyncMergerTest {

    private val merger = ThreeWaySyncMerger()

    @Test
    fun `first sync without base performs additive union across library, chapters, history, categories, and stores`() {
        val local = snapshot(
            deviceId = "local-device",
            createdAtEpochMs = 2_000L,
            categories = listOf(
                SyncCategory(name = "Reading", order = 0L, flags = 1L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/manga/shared",
                    title = "Shared Manga",
                    favorite = true,
                    favoriteAtEpochMs = 1_500L,
                    categoryNames = listOf("Reading"),
                    excludedScanlators = listOf("SlowScans"),
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", name = "Ch 1", read = true, bookmark = false, lastPageRead = 10),
                        SyncChapter(url = "/ch/2", name = "Ch 2", read = false, bookmark = true, lastPageRead = 5),
                    ),
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 1_800L, readDurationMs = 30_000L),
                    ),
                    tracks = listOf(
                        SyncTrack(trackerId = 1L, remoteId = 100L, lastChapterRead = 12.0, score = 8.0),
                    ),
                ),
                SyncManga(
                    sourceId = 2L,
                    url = "/manga/local-only",
                    title = "Local Only",
                    favorite = true,
                    favoriteAtEpochMs = 1_200L,
                ),
            ),
            sources = mapOf(1L to "Source One", 2L to "Source Two"),
            extensionStores = listOf(
                SyncExtensionStore(indexUrl = "https://local.example/index.json", name = "Local Store"),
            ),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = true,
                hideViolence = true,
                languagePriority = listOf("pt-BR", "en"),
            ),
        )

        val remote = snapshot(
            deviceId = "remote-device",
            createdAtEpochMs = 3_000L,
            categories = listOf(
                SyncCategory(name = "Completed", order = 1L, flags = 2L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/manga/shared",
                    title = "Shared Manga",
                    favorite = true,
                    favoriteAtEpochMs = 1_100L,
                    categoryNames = listOf("Completed"),
                    excludedScanlators = listOf("BadScans"),
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", name = "Ch 1", read = false, bookmark = true, lastPageRead = 18),
                        SyncChapter(url = "/ch/3", name = "Ch 3", read = true, bookmark = false, lastPageRead = 22),
                    ),
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 2_500L, readDurationMs = 20_000L),
                        SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 2_900L, readDurationMs = 45_000L),
                    ),
                    tracks = listOf(
                        SyncTrack(trackerId = 1L, remoteId = 100L, lastChapterRead = 15.0, score = 9.0),
                    ),
                ),
                SyncManga(
                    sourceId = 3L,
                    url = "/manga/remote-only",
                    title = "Remote Only",
                    favorite = true,
                    favoriteAtEpochMs = 1_400L,
                ),
            ),
            sources = mapOf(1L to "Source One", 3L to "Source Three"),
            extensionStores = listOf(
                SyncExtensionStore(indexUrl = "https://remote.example/index.json", name = "Remote Store"),
            ),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = false,
                hideViolence = false,
                languagePriority = listOf("en", "ja"),
            ),
        )

        val outcome = merger.merge(
            base = null,
            local = local,
            remote = remote,
            mergedDeviceId = "merged-device",
            nowEpochMs = 5_000L,
            appVersion = "2.0.0",
        )

        outcome.hasLocalDestructiveChanges shouldBe false
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe true
        outcome.merged.deviceId shouldBe "merged-device"
        outcome.merged.createdAtEpochMs shouldBe 5_000L
        outcome.merged.appVersion shouldBe "2.0.0"

        outcome.merged.categories.map { it.name } shouldBe listOf("Completed", "Reading")
        outcome.merged.extensionStores.map { it.indexUrl } shouldBe listOf(
            "https://local.example/index.json",
            "https://remote.example/index.json",
        )
        outcome.merged.sources shouldBe mapOf(
            1L to "Source One",
            2L to "Source Two",
            3L to "Source Three",
        )
        outcome.merged.sharedPreferences shouldBe SyncSharedPreferences(
            hideHentai = false,
            hideViolence = true,
            languagePriority = listOf("pt-BR", "en", "ja"),
        )

        outcome.merged.mangas.map { it.sourceId to it.url } shouldBe listOf(
            1L to "/manga/shared",
            2L to "/manga/local-only",
            3L to "/manga/remote-only",
        )

        val shared = outcome.merged.mangas.first { it.url == "/manga/shared" }
        shared.favorite shouldBe true
        shared.favoriteAtEpochMs shouldBe 1_100L
        shared.categoryNames shouldBe listOf("Completed", "Reading")
        shared.excludedScanlators shouldBe listOf("BadScans", "SlowScans")
        shared.chapters shouldBe listOf(
            SyncChapter(url = "/ch/1", name = "Ch 1", read = true, bookmark = true, lastPageRead = 18),
            SyncChapter(url = "/ch/2", name = "Ch 2", read = false, bookmark = true, lastPageRead = 5),
            SyncChapter(url = "/ch/3", name = "Ch 3", read = true, bookmark = false, lastPageRead = 22),
        )
        shared.history shouldBe listOf(
            SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 2_500L, readDurationMs = 30_000L),
            SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 2_900L, readDurationMs = 45_000L),
        )
        shared.tracks shouldBe listOf(
            SyncTrack(trackerId = 1L, remoteId = 100L, lastChapterRead = 15.0, score = 9.0),
        )
    }

    @Test
    fun `local unfavorite since base removes favorite when remote unchanged and sets needsRemoteUpload = true`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(sourceId = 1L, url = "/m/1", title = "Manga 1", favorite = true, favoriteAtEpochMs = 500L),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(sourceId = 1L, url = "/m/1", title = "Manga 1", favorite = false, favoriteAtEpochMs = null),
            ),
        )
        val remote = base.copy(deviceId = "remote", createdAtEpochMs = 1_500L)

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        outcome.merged.mangas.single().favorite shouldBe false
        outcome.merged.mangas.single().favoriteAtEpochMs shouldBe null
        outcome.needsLocalApply shouldBe false
        outcome.needsRemoteUpload shouldBe true
        outcome.hasLocalDestructiveChanges shouldBe false
    }

    @Test
    fun `remote unfavorite since base removes favorite locally and sets hasLocalDestructiveChanges = true`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(sourceId = 1L, url = "/m/1", title = "Manga 1", favorite = true, favoriteAtEpochMs = 500L),
            ),
        )
        val local = base.copy(deviceId = "local", createdAtEpochMs = 1_500L)
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(sourceId = 1L, url = "/m/1", title = "Manga 1", favorite = false, favoriteAtEpochMs = null),
            ),
        )

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        outcome.merged.mangas.single().favorite shouldBe false
        outcome.merged.mangas.single().favoriteAtEpochMs shouldBe null
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe false
        outcome.hasLocalDestructiveChanges shouldBe true
    }

    @Test
    fun `local chapter unread and page rollback propagate when remote unchanged`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = true, bookmark = true, lastPageRead = 25),
                    ),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = false, bookmark = false, lastPageRead = 4),
                    ),
                ),
            ),
        )
        val remote = base.copy(deviceId = "remote", createdAtEpochMs = 1_500L)

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        val ch1 = outcome.merged.mangas.single().chapters.single()
        ch1.read shouldBe false
        ch1.bookmark shouldBe false
        ch1.lastPageRead shouldBe 4
        outcome.needsLocalApply shouldBe false
        outcome.needsRemoteUpload shouldBe true
        outcome.hasLocalDestructiveChanges shouldBe false
    }

    @Test
    fun `remote chapter unread on ch1 while local reads ch2 preserves both changes`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = true, lastPageRead = 20),
                        SyncChapter(url = "/ch/2", read = false, lastPageRead = 0),
                    ),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = true, lastPageRead = 20),
                        SyncChapter(url = "/ch/2", read = true, lastPageRead = 15),
                    ),
                ),
            ),
        )
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_500L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = false, lastPageRead = 0),
                        SyncChapter(url = "/ch/2", read = false, lastPageRead = 0),
                    ),
                ),
            ),
        )

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        val chapters = outcome.merged.mangas.single().chapters
        chapters shouldBe listOf(
            SyncChapter(url = "/ch/1", read = false, lastPageRead = 0),
            SyncChapter(url = "/ch/2", read = true, lastPageRead = 15),
        )
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe true
        outcome.hasLocalDestructiveChanges shouldBe true
    }

    @Test
    fun `concurrent chapter edit picks side with newer history readAt, falling back to OR and max page on tie`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = false, bookmark = false, lastPageRead = 1),
                        SyncChapter(url = "/ch/2", read = false, bookmark = false, lastPageRead = 1),
                        SyncChapter(url = "/ch/3", read = false, bookmark = false, lastPageRead = 1),
                    ),
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 900L, readDurationMs = 10_000L),
                        SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 900L, readDurationMs = 10_000L),
                        SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 900L, readDurationMs = 10_000L),
                    ),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 4_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        // Remote will have newer readAt -> remote wins even with read=false and lower page
                        SyncChapter(url = "/ch/1", read = true, bookmark = false, lastPageRead = 25),
                        // Local will have newer readAt -> local wins
                        SyncChapter(url = "/ch/2", read = false, bookmark = true, lastPageRead = 8),
                        // Tie on readAt -> OR read/bookmark, max page
                        SyncChapter(url = "/ch/3", read = true, bookmark = false, lastPageRead = 12),
                    ),
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 2_000L, readDurationMs = 20_000L),
                        SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 3_500L, readDurationMs = 25_000L),
                        SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 3_000L, readDurationMs = 15_000L),
                    ),
                ),
            ),
        )
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 3_800L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    chapters = listOf(
                        SyncChapter(url = "/ch/1", read = false, bookmark = true, lastPageRead = 10),
                        SyncChapter(url = "/ch/2", read = true, bookmark = false, lastPageRead = 20),
                        SyncChapter(url = "/ch/3", read = false, bookmark = true, lastPageRead = 19),
                    ),
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 3_000L, readDurationMs = 18_000L),
                        SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 2_500L, readDurationMs = 30_000L),
                        SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 3_000L, readDurationMs = 22_000L),
                    ),
                ),
            ),
        )

        val outcome = merger.merge(base, local, remote, "local", 5_000L, "1.0.0")

        val mergedManga = outcome.merged.mangas.single()
        mergedManga.chapters shouldBe listOf(
            SyncChapter(url = "/ch/1", read = false, bookmark = true, lastPageRead = 10),
            SyncChapter(url = "/ch/2", read = false, bookmark = true, lastPageRead = 8),
            SyncChapter(url = "/ch/3", read = true, bookmark = true, lastPageRead = 19),
        )
        mergedManga.history shouldBe listOf(
            SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 3_000L, readDurationMs = 20_000L),
            SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 3_500L, readDurationMs = 30_000L),
            SyncHistory(chapterUrl = "/ch/3", readAtEpochMs = 3_000L, readDurationMs = 22_000L),
        )
        outcome.hasLocalDestructiveChanges shouldBe true
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe true
    }

    @Test
    fun `local category deletion removes category and its manga assignment when remote unchanged`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            categories = listOf(
                SyncCategory(name = "Action", order = 0L),
                SyncCategory(name = "Reading", order = 1L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    categoryNames = listOf("Action", "Reading"),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            categories = listOf(SyncCategory(name = "Reading", order = 0L)),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    categoryNames = listOf("Reading"),
                ),
            ),
        )
        val remote = base.copy(deviceId = "remote", createdAtEpochMs = 1_500L)

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        outcome.merged.categories shouldBe listOf(SyncCategory(name = "Reading", order = 0L))
        outcome.merged.mangas.single().categoryNames shouldBe listOf("Reading")
        outcome.needsLocalApply shouldBe false
        outcome.needsRemoteUpload shouldBe true
        outcome.hasLocalDestructiveChanges shouldBe false
    }

    @Test
    fun `remote category deletion removes category locally and sets hasLocalDestructiveChanges = true`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            categories = listOf(
                SyncCategory(name = "Action", order = 0L),
                SyncCategory(name = "Reading", order = 1L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    categoryNames = listOf("Action", "Reading"),
                ),
            ),
        )
        val local = base.copy(deviceId = "local", createdAtEpochMs = 1_500L)
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_000L,
            categories = listOf(SyncCategory(name = "Reading", order = 0L)),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    categoryNames = listOf("Reading"),
                ),
            ),
        )

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        outcome.merged.categories shouldBe listOf(SyncCategory(name = "Reading", order = 0L))
        outcome.merged.mangas.single().categoryNames shouldBe listOf("Reading")
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe false
        outcome.hasLocalDestructiveChanges shouldBe true
    }

    @Test
    fun `concurrent manga metadata and category conflict resolves by newer snapshot createdAtEpochMs`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            categories = listOf(
                SyncCategory(name = "Reading", order = 0L),
                SyncCategory(name = "Completed", order = 1L),
                SyncCategory(name = "Paused", order = 2L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    title = "Old Title",
                    favorite = true,
                    favoriteAtEpochMs = 900L,
                    notes = "base note",
                    viewerFlags = 1L,
                    chapterFlags = 2L,
                    categoryNames = listOf("Reading"),
                    excludedScanlators = listOf("BaseScan"),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    title = "Local Title",
                    favorite = true,
                    favoriteAtEpochMs = 800L,
                    notes = "local note",
                    viewerFlags = 10L,
                    chapterFlags = 20L,
                    categoryNames = listOf("Paused"),
                    excludedScanlators = listOf("LocalScan"),
                ),
            ),
        )
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 3_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    title = "Remote Title",
                    favorite = true,
                    favoriteAtEpochMs = 850L,
                    notes = "remote note",
                    viewerFlags = 11L,
                    chapterFlags = 21L,
                    categoryNames = listOf("Completed"),
                    excludedScanlators = listOf("RemoteScan"),
                ),
            ),
        )

        val remoteWinsOutcome = merger.merge(base, local, remote, "local", 4_000L, "1.0.0")
        val remoteMerged = remoteWinsOutcome.merged.mangas.single()
        remoteMerged.title shouldBe "Remote Title"
        remoteMerged.notes shouldBe "remote note"
        remoteMerged.viewerFlags shouldBe 11L
        remoteMerged.chapterFlags shouldBe 21L
        remoteMerged.categoryNames shouldBe listOf("Completed")
        remoteMerged.excludedScanlators shouldBe listOf("RemoteScan")
        remoteMerged.favorite shouldBe true
        remoteMerged.favoriteAtEpochMs shouldBe 800L

        val localNewerOutcome = merger.merge(
            base = base,
            local = local.copy(createdAtEpochMs = 5_000L),
            remote = remote,
            mergedDeviceId = "local",
            nowEpochMs = 6_000L,
            appVersion = "1.0.0",
        )
        val localMerged = localNewerOutcome.merged.mangas.single()
        localMerged.title shouldBe "Local Title"
        localMerged.notes shouldBe "local note"
        localMerged.viewerFlags shouldBe 10L
        localMerged.chapterFlags shouldBe 20L
        localMerged.categoryNames shouldBe listOf("Paused")
        localMerged.excludedScanlators shouldBe listOf("LocalScan")
        localMerged.favoriteAtEpochMs shouldBe 800L
    }

    @Test
    fun `extension stores and shared preferences (hideHentai, hideViolence, languagePriority) follow 3-way rules`() {
        val storeA = SyncExtensionStore(indexUrl = "https://a.example/index.json", name = "Store A")
        val storeB = SyncExtensionStore(indexUrl = "https://b.example/index.json", name = "Store B")
        val storeC = SyncExtensionStore(indexUrl = "https://c.example/index.json", name = "Store C")

        val base = snapshot(
            createdAtEpochMs = 1_000L,
            extensionStores = listOf(storeA, storeB),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = true,
                hideViolence = false,
                languagePriority = listOf("en", "ja"),
            ),
        )
        // Local deletes storeA, changes hideHentai=false, leaves hideViolence & languagePriority unchanged
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            extensionStores = listOf(storeB),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = false,
                hideViolence = false,
                languagePriority = listOf("en", "ja"),
            ),
        )
        // Remote adds storeC, edits storeB name, changes hideViolence=true & languagePriority=["pt-BR", "en"]
        val storeBEdited = storeB.copy(name = "Store B Updated")
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_500L,
            extensionStores = listOf(storeA, storeBEdited, storeC),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = true,
                hideViolence = true,
                languagePriority = listOf("pt-BR", "en"),
            ),
        )

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        outcome.merged.extensionStores shouldBe listOf(storeBEdited, storeC)
        outcome.merged.sharedPreferences shouldBe SyncSharedPreferences(
            hideHentai = false,
            hideViolence = true,
            languagePriority = listOf("pt-BR", "en"),
        )
        outcome.hasLocalDestructiveChanges shouldBe false
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe true

        // Remote deleting a local extension store sets hasLocalDestructiveChanges = true
        val remoteDeletesStoreB = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_500L,
            extensionStores = listOf(storeA),
        )
        val deleteOutcome = merger.merge(
            base = base,
            local = base.copy(deviceId = "local", createdAtEpochMs = 1_500L),
            remote = remoteDeletesStoreB,
            mergedDeviceId = "local",
            nowEpochMs = 3_000L,
            appVersion = "1.0.0",
        )
        deleteOutcome.merged.extensionStores shouldBe listOf(storeA)
        deleteOutcome.hasLocalDestructiveChanges shouldBe true
        deleteOutcome.needsLocalApply shouldBe true
        deleteOutcome.needsRemoteUpload shouldBe false

        // Concurrent languagePriority edit picks newer createdAtEpochMs
        val localLangConflict = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            sharedPreferences = SyncSharedPreferences(languagePriority = listOf("fr", "en")),
        )
        val remoteLangConflict = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 3_000L,
            sharedPreferences = SyncSharedPreferences(languagePriority = listOf("es", "en")),
        )
        val conflictOutcome = merger.merge(base, localLangConflict, remoteLangConflict, "local", 4_000L, "1.0.0")
        conflictOutcome.merged.sharedPreferences.languagePriority shouldBe listOf("es", "en")
    }

    @Test
    fun `identical local and remote produces needsLocalApply = false and needsRemoteUpload = false`() {
        val local = snapshot(
            deviceId = "device-a",
            createdAtEpochMs = 1_000L,
            appVersion = "1.0.0",
            categories = listOf(
                SyncCategory(name = "Reading", order = 1L),
                SyncCategory(name = "Action", order = 0L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 2L,
                    url = "/m/2",
                    favorite = true,
                    genre = listOf("Drama", "Action"),
                    categoryNames = listOf("Reading", "Action"),
                    excludedScanlators = listOf("ZScan", "AScan"),
                    chapters = listOf(
                        SyncChapter(url = "/ch/2", read = true, lastPageRead = 10),
                        SyncChapter(url = "/ch/1", read = true, lastPageRead = 20),
                    ),
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/2", readAtEpochMs = 200L, readDurationMs = 50L),
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 100L, readDurationMs = 30L),
                    ),
                    tracks = listOf(
                        SyncTrack(trackerId = 2L, remoteId = 20L),
                        SyncTrack(trackerId = 1L, remoteId = 10L),
                    ),
                ),
                SyncManga(sourceId = 1L, url = "/m/1", favorite = true),
            ),
            sources = mapOf(2L to "Two", 1L to "One"),
            extensionStores = listOf(
                SyncExtensionStore(indexUrl = "https://z.example/index.json", name = "Z"),
                SyncExtensionStore(indexUrl = "https://a.example/index.json", name = "A"),
            ),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = false,
                hideViolence = true,
                languagePriority = listOf("pt-BR", "en"),
            ),
        )

        // Semantically identical to local, with reversed collection orders and different header fields
        val remote = snapshot(
            deviceId = "device-b",
            createdAtEpochMs = 9_999L,
            appVersion = "2.5.0",
            categories = local.categories.reversed(),
            mangas = local.mangas.reversed().map { manga ->
                manga.copy(
                    genre = manga.genre.reversed(),
                    categoryNames = manga.categoryNames.reversed(),
                    excludedScanlators = manga.excludedScanlators.reversed(),
                    chapters = manga.chapters.reversed(),
                    history = manga.history.reversed(),
                    tracks = manga.tracks.reversed(),
                )
            },
            sources = linkedMapOf(1L to "One", 2L to "Two"),
            extensionStores = local.extensionStores.reversed(),
            sharedPreferences = local.sharedPreferences,
        )

        val firstSyncOutcome = merger.merge(null, local, remote, "device-a", 10_000L, "2.5.0")
        firstSyncOutcome.needsLocalApply shouldBe false
        firstSyncOutcome.needsRemoteUpload shouldBe false
        firstSyncOutcome.hasLocalDestructiveChanges shouldBe false

        val threeWayOutcome = merger.merge(local, local, remote, "device-a", 10_000L, "2.5.0")
        threeWayOutcome.needsLocalApply shouldBe false
        threeWayOutcome.needsRemoteUpload shouldBe false
        threeWayOutcome.hasLocalDestructiveChanges shouldBe false
    }

    @Test
    fun `history deleted on one side and read later on the other keeps the newer read`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 900L, readDurationMs = 10_000L),
                    ),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 3_000L,
            mangas = listOf(
                SyncManga(sourceId = 1L, url = "/m/1", favorite = true, history = emptyList()),
            ),
        )
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    history = listOf(
                        SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 1_800L, readDurationMs = 25_000L),
                    ),
                ),
            ),
        )

        val outcome = merger.merge(base, local, remote, "local", 4_000L, "1.0.0")

        outcome.merged.mangas.single().history shouldBe listOf(
            SyncHistory(chapterUrl = "/ch/1", readAtEpochMs = 1_800L, readDurationMs = 25_000L),
        )
        outcome.needsLocalApply shouldBe true
        outcome.needsRemoteUpload shouldBe false
    }

    @Test
    fun `local excluded scanlator removal propagates when remote unchanged`() {
        val base = snapshot(
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    excludedScanlators = listOf("ScanA", "ScanB"),
                ),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    excludedScanlators = listOf("ScanA"),
                ),
            ),
        )
        val remote = base.copy(deviceId = "remote", createdAtEpochMs = 1_500L)

        val outcome = merger.merge(base, local, remote, "local", 3_000L, "1.0.0")

        outcome.merged.mangas.single().excludedScanlators shouldBe listOf("ScanA")
        outcome.needsLocalApply shouldBe false
        outcome.needsRemoteUpload shouldBe true
        outcome.hasLocalDestructiveChanges shouldBe false
    }

    @Test
    fun `tracks with same trackerId and different remoteIds converge to a single SyncTrack`() {
        val localTrack = SyncTrack(
            trackerId = 1L,
            remoteId = 100L,
            title = "Local Match",
            lastChapterRead = 12.0,
        )
        val remoteTrack = SyncTrack(
            trackerId = 1L,
            remoteId = 200L,
            title = "Remote Match",
            lastChapterRead = 18.0,
        )
        val local = snapshot(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    tracks = listOf(localTrack),
                ),
            ),
        )
        val remote = snapshot(
            deviceId = "remote",
            createdAtEpochMs = 3_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    tracks = listOf(remoteTrack),
                ),
            ),
        )

        val firstSyncOutcome = merger.merge(null, local, remote, "local", 4_000L, "1.0.0")
        firstSyncOutcome.merged.mangas.single().tracks shouldBe listOf(remoteTrack)

        val base = snapshot(
            deviceId = "base",
            createdAtEpochMs = 1_000L,
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = true,
                    tracks = listOf(SyncTrack(trackerId = 1L, remoteId = 50L, lastChapterRead = 5.0)),
                ),
            ),
        )
        val threeWayOutcome = merger.merge(base, local, remote, "local", 4_000L, "1.0.0")
        threeWayOutcome.merged.mangas.single().tracks shouldBe listOf(remoteTrack)
    }

    @Test
    fun `hiddenFromShelf merges entries on first sync and respects undo and re-hide in 3-way merge`() {
        val firstSyncLocal = snapshot(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            sharedPreferences = SyncSharedPreferences(
                hiddenFromShelf = mapOf("1|/a" to 1_000L, "1|/shared" to 2_000L),
            ),
        )
        val firstSyncRemote = snapshot(
            deviceId = "remote",
            createdAtEpochMs = 2_500L,
            sharedPreferences = SyncSharedPreferences(
                hiddenFromShelf = mapOf("1|/b" to 1_500L, "1|/shared" to 3_000L),
            ),
        )
        val firstOutcome = merger.merge(null, firstSyncLocal, firstSyncRemote, "local", 4_000L, "1.0.0")
        firstOutcome.merged.sharedPreferences.hiddenFromShelf shouldBe mapOf(
            "1|/a" to 1_000L,
            "1|/b" to 1_500L,
            "1|/shared" to 3_000L,
        )

        val base = snapshot(
            deviceId = "base",
            createdAtEpochMs = 1_000L,
            sharedPreferences = SyncSharedPreferences(
                hiddenFromShelf = mapOf("1|/undo" to 500L, "1|/rehide" to 500L),
            ),
        )
        val local = base.copy(
            deviceId = "local",
            createdAtEpochMs = 2_000L,
            sharedPreferences = SyncSharedPreferences(
                hiddenFromShelf = mapOf("1|/local-new" to 2_000L, "1|/rehide" to 500L),
            ),
        )
        val remote = base.copy(
            deviceId = "remote",
            createdAtEpochMs = 2_500L,
            sharedPreferences = SyncSharedPreferences(
                hiddenFromShelf = mapOf(
                    "1|/undo" to 500L,
                    "1|/rehide" to 2_500L,
                    "1|/remote-new" to 2_400L,
                ),
            ),
        )
        val threeWayOutcome = merger.merge(base, local, remote, "local", 4_000L, "1.0.0")
        threeWayOutcome.merged.sharedPreferences.hiddenFromShelf shouldBe mapOf(
            "1|/local-new" to 2_000L,
            "1|/rehide" to 2_500L,
            "1|/remote-new" to 2_400L,
        )
    }

    private fun snapshot(
        deviceId: String = "device",
        createdAtEpochMs: Long = 1_000L,
        appVersion: String = "1.0.0",
        categories: List<SyncCategory> = emptyList(),
        mangas: List<SyncManga> = emptyList(),
        sources: Map<Long, String> = emptyMap(),
        extensionStores: List<SyncExtensionStore> = emptyList(),
        sharedPreferences: SyncSharedPreferences = SyncSharedPreferences(),
    ) = SyncSnapshot(
        deviceId = deviceId,
        createdAtEpochMs = createdAtEpochMs,
        appVersion = appVersion,
        categories = categories,
        mangas = mangas,
        sources = sources,
        extensionStores = extensionStores,
        sharedPreferences = sharedPreferences,
    )
}
