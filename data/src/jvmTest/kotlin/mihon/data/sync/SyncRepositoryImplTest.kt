package mihon.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.db.SqlDriver
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import mihon.data.database.DatabaseRepositoryImpl
import mihon.domain.discover.hideHentaiPreference
import mihon.domain.discover.hideViolencePreference
import mihon.domain.discover.languagePriorityPreference
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository
import mihon.domain.sync.model.SyncCategory
import mihon.domain.sync.model.SyncChapter
import mihon.domain.sync.model.SyncExtensionStore
import mihon.domain.sync.model.SyncHistory
import mihon.domain.sync.model.SyncManga
import mihon.domain.sync.model.SyncSharedPreferences
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.model.SyncTrack
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.JvmPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.createJvmSqlDriver
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.source.StubSourceRepositoryImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.model.Track
import java.nio.file.Path
import kotlin.time.Instant

class SyncRepositoryImplTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `exportSnapshot captures favorites, read non-favorites, chapters, history, tracks, sources, and prefs`() =
        runTest {
            val env = createTestEnv(
                dbName = "export.db",
                prefsName = "export-prefs.json",
                installedSources = mapOf(
                    10L to StubSource(id = 10L, lang = "en", name = "Installed Source"),
                ),
            )
            env.use {
                // Categories
                env.categoryRepository.insert(NewCategory(name = "Action", flags = 1L))
                env.categoryRepository.insert(NewCategory(name = "Sci-Fi", flags = 2L))
                val categoriesByName = env.categoryRepository.getAll()
                    .filterNot { it.isSystemCategory }
                    .associateBy { it.name }

                // Stub source for non-installed sourceId
                env.stubSourceRepository.upsertStubSource(id = 20L, lang = "pt-BR", name = "Stub Source")

                // Extension store
                env.extensionStoreRepository.upsert(
                    ExtensionStore(
                        indexUrl = "https://repo.example/index.min.json",
                        name = "Example Repo",
                        badgeLabel = "EX",
                        signingKey = "abc123",
                        contact = ExtensionStore.Contact(
                            website = "https://repo.example",
                            discord = "https://discord.gg/example",
                        ),
                        isLegacy = false,
                        extensionListUrl = "https://repo.example/list.json",
                        iconUrl = "https://repo.example/icon.png",
                    ),
                )

                // Shared preferences
                hideHentaiPreference(env.preferenceStore).set(false)
                hideViolencePreference(env.preferenceStore).set(true)
                languagePriorityPreference(env.preferenceStore).set(listOf("pt-BR", "ja", "en"))

                // Favorited manga with chapters, history, tracks, categories, excluded scanlators
                val favManga = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 10L,
                            url = "/manga/one-piece",
                            title = "One Piece",
                            author = "Eiichiro Oda",
                            artist = "Eiichiro Oda",
                            description = "Pirates",
                            genre = listOf("Action", "Adventure"),
                            status = 1L,
                            thumbnailUrl = "https://img.example/op.jpg",
                            favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                            viewerFlags = 3L,
                            chapterFlags = 5L,
                            initialized = true,
                        ),
                    ),
                ).single()
                env.database.mangaQueries.update(
                    userFavoriteAtSet = false,
                    userFavoriteAt = null,
                    userNotes = "Peak fiction",
                    userReaderFlags = 3L,
                    userChapterFlags = 5L,
                    stateChapterLastUpdate = null,
                    stateChapterNextUpdate = null,
                    stateChapterFetchInterval = null,
                    stateCoverLastModified = null,
                    id = favManga.id,
                )
                env.mangaRepository.setMangaCategories(
                    favManga.id,
                    listOf(categoriesByName.getValue("Action").id, categoriesByName.getValue("Sci-Fi").id),
                )
                env.mangaRepository.setExcludedScanlators(favManga.id, setOf("BadScan"))

                val favChapters = env.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = favManga.id,
                            url = "/ch/1",
                            name = "Chapter 1",
                            read = true,
                            bookmark = true,
                            lastPageRead = 18,
                            chapterNumber = 1.0,
                            scanlator = "GoodScan",
                            sourceOrder = 0L,
                            dateFetch = Instant.fromEpochMilliseconds(1_700_000_100_000L),
                            dateUpload = Instant.fromEpochMilliseconds(1_699_000_000_000L),
                        ),
                    ),
                    updated = emptyList(),
                )
                env.historyRepository.upsertHistory(
                    HistoryUpdate(
                        chapterId = favChapters.single().id,
                        readAt = Instant.fromEpochMilliseconds(1_700_000_200_000L),
                        sessionReadDuration = 45_000L,
                    ),
                )
                env.trackRepository.upsert(
                    Track(
                        id = 0L,
                        mangaId = favManga.id,
                        trackerId = 1L,
                        remoteId = 999L,
                        libraryId = 77L,
                        title = "One Piece",
                        lastChapterRead = 100.0,
                        totalChapters = 1100L,
                        status = 1L,
                        score = 9.5,
                        remoteUrl = "https://mal.example/manga/999",
                        startDate = Instant.fromEpochMilliseconds(1_600_000_000_000L),
                        finishDate = null,
                        private = true,
                    ),
                )

                // Read non-favorite manga (favoriteAt = null, has read chapter)
                val readNonFav = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 20L,
                            url = "/manga/unfav-read",
                            title = "Unfavorited Read Manga",
                            favoriteAt = null,
                        ),
                    ),
                ).single()
                val nonFavChapters = env.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = readNonFav.id,
                            url = "/ch/unfav-1",
                            name = "Chapter 1",
                            read = true,
                            bookmark = false,
                            lastPageRead = 7,
                            chapterNumber = 1.0,
                            dateFetch = Instant.fromEpochMilliseconds(1_700_000_300_000L),
                        ),
                    ),
                    updated = emptyList(),
                )
                env.historyRepository.upsertHistory(
                    HistoryUpdate(
                        chapterId = nonFavChapters.single().id,
                        readAt = Instant.fromEpochMilliseconds(1_700_000_400_000L),
                        sessionReadDuration = 12_000L,
                    ),
                )

                // Unfavorited & unread manga should NOT be exported
                val unreadNonFav = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 10L,
                            url = "/manga/cached-only",
                            title = "Cached Only",
                            favoriteAt = null,
                        ),
                    ),
                ).single()
                val _ = env.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = unreadNonFav.id,
                            url = "/ch/unread",
                            name = "Unread",
                            read = false,
                            lastPageRead = 0,
                        ),
                    ),
                    updated = emptyList(),
                )

                val snapshot = env.syncRepository.exportSnapshot(
                    deviceId = "dev-desktop",
                    createdAtEpochMs = 1_700_100_000_000L,
                    appVersion = "1.2.3",
                )

                snapshot.deviceId shouldBe "dev-desktop"
                snapshot.createdAtEpochMs shouldBe 1_700_100_000_000L
                snapshot.appVersion shouldBe "1.2.3"

                snapshot.categories shouldContainExactly listOf(
                    SyncCategory(name = "Action", order = 0L, flags = 1L),
                    SyncCategory(name = "Sci-Fi", order = 1L, flags = 2L),
                )

                snapshot.mangas shouldHaveSize 2
                val exportedFav = snapshot.mangas.single { it.url == "/manga/one-piece" }
                exportedFav.sourceId shouldBe 10L
                exportedFav.title shouldBe "One Piece"
                exportedFav.favorite shouldBe true
                exportedFav.favoriteAtEpochMs shouldBe 1_700_000_000_000L
                exportedFav.author shouldBe "Eiichiro Oda"
                exportedFav.artist shouldBe "Eiichiro Oda"
                exportedFav.description shouldBe "Pirates"
                exportedFav.genre shouldBe listOf("Action", "Adventure")
                exportedFav.status shouldBe 1L
                exportedFav.thumbnailUrl shouldBe "https://img.example/op.jpg"
                exportedFav.viewerFlags shouldBe 3L
                exportedFav.chapterFlags shouldBe 5L
                exportedFav.notes shouldBe "Peak fiction"
                exportedFav.categoryNames shouldContainExactlyInAnyOrder listOf("Action", "Sci-Fi")
                exportedFav.excludedScanlators shouldContainExactly listOf("BadScan")
                exportedFav.chapters shouldContainExactly listOf(
                    SyncChapter(
                        url = "/ch/1",
                        name = "Chapter 1",
                        read = true,
                        bookmark = true,
                        lastPageRead = 18,
                        chapterNumber = 1.0,
                        scanlator = "GoodScan",
                        sourceOrder = 0L,
                        dateFetchEpochMs = 1_700_000_100_000L,
                        dateUploadEpochMs = 1_699_000_000_000L,
                    ),
                )
                exportedFav.history shouldContainExactly listOf(
                    SyncHistory(
                        chapterUrl = "/ch/1",
                        readAtEpochMs = 1_700_000_200_000L,
                        readDurationMs = 45_000L,
                    ),
                )
                exportedFav.tracks shouldContainExactly listOf(
                    SyncTrack(
                        trackerId = 1L,
                        remoteId = 999L,
                        libraryId = 77L,
                        title = "One Piece",
                        lastChapterRead = 100.0,
                        totalChapters = 1100L,
                        status = 1L,
                        score = 9.5,
                        remoteUrl = "https://mal.example/manga/999",
                        startDateEpochMs = 1_600_000_000_000L,
                        finishDateEpochMs = null,
                        isPrivate = true,
                    ),
                )

                val exportedNonFav = snapshot.mangas.single { it.url == "/manga/unfav-read" }
                exportedNonFav.sourceId shouldBe 20L
                exportedNonFav.favorite shouldBe false
                exportedNonFav.favoriteAtEpochMs.shouldBeNull()
                exportedNonFav.chapters.single().read shouldBe true
                exportedNonFav.chapters.single().lastPageRead shouldBe 7
                exportedNonFav.history.single().readDurationMs shouldBe 12_000L

                snapshot.sources shouldContainExactly mapOf(
                    10L to "Installed Source",
                    20L to "Stub Source",
                )

                snapshot.extensionStores shouldContainExactly listOf(
                    SyncExtensionStore(
                        indexUrl = "https://repo.example/index.min.json",
                        name = "Example Repo",
                        badgeLabel = "EX",
                        signingKey = "abc123",
                        contactWebsite = "https://repo.example",
                        contactDiscord = "https://discord.gg/example",
                        isLegacy = false,
                        extensionListUrl = "https://repo.example/list.json",
                        iconUrl = "https://repo.example/icon.png",
                    ),
                )

                snapshot.sharedPreferences shouldBe SyncSharedPreferences(
                    hideHentai = false,
                    hideViolence = true,
                    languagePriority = listOf("pt-BR", "ja", "en"),
                )
            }
        }

    @Test
    fun `applySnapshot inserts mangas, categories, chapters, history, tracks, stub sources, and extension stores`() =
        runTest {
            val env = createTestEnv(
                dbName = "apply-insert.db",
                prefsName = "apply-insert-prefs.json",
                installedSources = mapOf(
                    10L to StubSource(id = 10L, lang = "en", name = "Already Installed"),
                ),
            )
            env.use {
                val snapshot = SyncSnapshot(
                    deviceId = "dev-phone",
                    createdAtEpochMs = 1_700_500_000_000L,
                    appVersion = "1.0.0",
                    categories = listOf(
                        SyncCategory(name = "Reading", order = 0L, flags = 4L),
                        SyncCategory(name = "Completed", order = 1L, flags = 8L),
                    ),
                    mangas = listOf(
                        SyncManga(
                            sourceId = 20L,
                            url = "/manga/berserk",
                            title = "Berserk",
                            favorite = true,
                            favoriteAtEpochMs = 1_700_000_000_000L,
                            author = "Kentaro Miura",
                            artist = "Kentaro Miura",
                            description = "Dark fantasy",
                            genre = listOf("Action", "Drama"),
                            status = 2L,
                            thumbnailUrl = "https://img.example/berserk.jpg",
                            viewerFlags = 2L,
                            chapterFlags = 6L,
                            notes = "Masterpiece",
                            categoryNames = listOf("Reading"),
                            excludedScanlators = listOf("SpamScan", "LowRes"),
                            chapters = listOf(
                                SyncChapter(
                                    url = "/berserk/1",
                                    name = "Prologue",
                                    read = true,
                                    bookmark = true,
                                    lastPageRead = 42,
                                    chapterNumber = 1.0,
                                    scanlator = "DarkHorse",
                                    sourceOrder = 0L,
                                    dateFetchEpochMs = 1_700_000_010_000L,
                                    dateUploadEpochMs = 1_650_000_000_000L,
                                ),
                            ),
                            history = listOf(
                                SyncHistory(
                                    chapterUrl = "/berserk/1",
                                    readAtEpochMs = 1_700_000_020_000L,
                                    readDurationMs = 90_000L,
                                ),
                            ),
                            tracks = listOf(
                                SyncTrack(
                                    trackerId = 2L,
                                    remoteId = 30002L,
                                    libraryId = 55L,
                                    title = "Berserk",
                                    lastChapterRead = 364.0,
                                    totalChapters = 375L,
                                    status = 1L,
                                    score = 10.0,
                                    remoteUrl = "https://anilist.co/manga/30002",
                                    startDateEpochMs = 1_610_000_000_000L,
                                    finishDateEpochMs = null,
                                    isPrivate = false,
                                ),
                            ),
                        ),
                    ),
                    sources = mapOf(
                        10L to "Remote Name For Installed",
                        20L to "Remote Uninstalled Source",
                    ),
                    extensionStores = listOf(
                        SyncExtensionStore(
                            indexUrl = "https://keiyoushi.example/index.min.json",
                            name = "Keiyoushi",
                            badgeLabel = "KY",
                            signingKey = "key1",
                            contactWebsite = "https://keiyoushi.example",
                            contactDiscord = null,
                            isLegacy = true,
                            extensionListUrl = null,
                            iconUrl = null,
                        ),
                    ),
                )

                env.syncRepository.applySnapshot(snapshot)

                val categories = env.categoryRepository.getAll().filterNot { it.isSystemCategory }
                categories.map { Triple(it.name, it.order, it.flags) } shouldContainExactly listOf(
                    Triple("Reading", 0L, 4L),
                    Triple("Completed", 1L, 8L),
                )

                val manga = env.mangaRepository.getMangaByUrlAndSourceId("/manga/berserk", 20L)
                manga.shouldNotBeNull()
                manga.title shouldBe "Berserk"
                manga.favorite shouldBe true
                manga.favoriteAt shouldBe Instant.fromEpochMilliseconds(1_700_000_000_000L)
                manga.viewerFlags shouldBe 2L
                manga.chapterFlags shouldBe 6L
                manga.notes shouldBe "Masterpiece"
                manga.genre shouldBe listOf("Action", "Drama")

                env.categoryRepository.getCategoriesByMangaId(manga.id).map { it.name }
                    .shouldContainExactly(listOf("Reading"))
                env.mangaRepository.getExcludedScanlators(manga.id)
                    .shouldContainExactlyInAnyOrder(listOf("SpamScan", "LowRes"))

                val chapters = env.chapterRepository.getChapterByMangaId(manga.id)
                chapters shouldHaveSize 1
                val ch = chapters.single()
                ch.url shouldBe "/berserk/1"
                ch.read shouldBe true
                ch.bookmark shouldBe true
                ch.lastPageRead shouldBe 42

                val history = env.historyRepository.getHistoryByMangaId(manga.id)
                history shouldHaveSize 1
                history.single().chapterId shouldBe ch.id
                history.single().readAt shouldBe Instant.fromEpochMilliseconds(1_700_000_020_000L)
                history.single().readDuration shouldBe 90_000L

                val tracks = env.trackRepository.getTracksByMangaId(manga.id)
                tracks shouldHaveSize 1
                tracks.single().trackerId shouldBe 2L
                tracks.single().remoteId shouldBe 30002L
                tracks.single().lastChapterRead shouldBe 364.0

                // Installed source (10L) was NOT overwritten as stub; uninstalled source (20L) WAS upserted
                env.stubSourceRepository.getStubSource(10L).shouldBeNull()
                env.stubSourceRepository.getStubSource(20L)?.name shouldBe "Remote Uninstalled Source"

                val stores = env.extensionStoreRepository.getAll()
                stores shouldHaveSize 1
                stores.single().indexUrl shouldBe "https://keiyoushi.example/index.min.json"
                stores.single().name shouldBe "Keiyoushi"
            }
        }

    @Test
    fun `applySnapshot persists removals and rollbacks across manga, chapters, history, tracks, and stores`() =
        runTest {
            val env = createTestEnv(
                dbName = "apply-removals.db",
                prefsName = "apply-removals-prefs.json",
            )
            env.use {
                // Seed initial local state
                env.categoryRepository.insert(NewCategory(name = "KeepCat", flags = 1L))
                env.categoryRepository.insert(NewCategory(name = "DeleteCat", flags = 2L))
                val initialCats = env.categoryRepository.getAll()
                    .filterNot { it.isSystemCategory }
                    .associateBy { it.name }

                env.extensionStoreRepository.upsert(
                    ExtensionStore(
                        indexUrl = "https://keep.example/index.min.json",
                        name = "Keep Store",
                        badgeLabel = "K",
                        signingKey = "k",
                        contact = ExtensionStore.Contact("https://keep.example", null),
                        isLegacy = false,
                        extensionListUrl = null,
                        iconUrl = null,
                    ),
                )
                env.extensionStoreRepository.upsert(
                    ExtensionStore(
                        indexUrl = "https://delete.example/index.min.json",
                        name = "Delete Store",
                        badgeLabel = "D",
                        signingKey = "d",
                        contact = ExtensionStore.Contact("https://delete.example", null),
                        isLegacy = false,
                        extensionListUrl = null,
                        iconUrl = null,
                    ),
                )

                // Manga 1: remains in snapshot with rolled-back chapter, history, track, and updated sets
                val manga1 = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 1L,
                            url = "/manga/1",
                            title = "Manga One",
                            favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                            viewerFlags = 9L,
                            chapterFlags = 9L,
                        ),
                    ),
                ).single()
                env.mangaRepository.setMangaCategories(
                    manga1.id,
                    listOf(initialCats.getValue("KeepCat").id, initialCats.getValue("DeleteCat").id),
                )
                env.mangaRepository.setExcludedScanlators(manga1.id, setOf("OldScan", "KeepScan"))
                val m1Chapters = env.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = manga1.id,
                            url = "/m1/ch1",
                            name = "Ch 1",
                            read = true,
                            bookmark = true,
                            lastPageRead = 25,
                            chapterNumber = 1.0,
                        ),
                        Chapter.create().copy(
                            mangaId = manga1.id,
                            url = "/m1/ch2",
                            name = "Ch 2",
                            read = true,
                            bookmark = false,
                            lastPageRead = 10,
                            chapterNumber = 2.0,
                        ),
                    ),
                    updated = emptyList(),
                )
                val ch1 = m1Chapters.single { it.url == "/m1/ch1" }
                val ch2 = m1Chapters.single { it.url == "/m1/ch2" }
                env.historyRepository.upsertHistory(
                    HistoryUpdate(ch1.id, Instant.fromEpochMilliseconds(1_700_000_100_000L), 60_000L),
                )
                env.historyRepository.upsertHistory(
                    HistoryUpdate(ch2.id, Instant.fromEpochMilliseconds(1_700_000_200_000L), 30_000L),
                )
                env.trackRepository.upsertAll(
                    listOf(
                        Track(0L, manga1.id, 1L, 101L, null, "M1", 10.0, 20L, 1L, 8.0, "", null, null, false),
                        Track(0L, manga1.id, 2L, 202L, null, "M1", 10.0, 20L, 1L, 8.0, "", null, null, false),
                    ),
                )

                // Manga 2: locally favorited, absent from snapshot -> unfavorite without deleting row
                val _ = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 1L,
                            url = "/manga/absent-unfav",
                            title = "Absent Unfavorited",
                            author = "Preserved Author",
                            favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                        ),
                    ),
                )

                // Manga 3: locally favorited, PRESENT in snapshot with favorite = false -> must be unfavorited
                val _ = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 1L,
                            url = "/manga/explicit-unfav",
                            title = "Explicit Unfavorited",
                            favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                        ),
                    ),
                )

                // Apply snapshot containing removals & rollbacks
                val mergedSnapshot = SyncSnapshot(
                    deviceId = "dev-merged",
                    createdAtEpochMs = 1_700_900_000_000L,
                    categories = listOf(
                        SyncCategory(name = "NewCat", order = 0L, flags = 5L),
                        SyncCategory(name = "KeepCat", order = 1L, flags = 7L),
                    ),
                    mangas = listOf(
                        SyncManga(
                            sourceId = 1L,
                            url = "/manga/1",
                            title = "Manga One",
                            favorite = true,
                            favoriteAtEpochMs = 1_700_000_000_000L,
                            viewerFlags = 1L,
                            chapterFlags = 2L,
                            notes = "Updated notes",
                            categoryNames = listOf("NewCat"),
                            excludedScanlators = listOf("KeepScan", "AddedScan"),
                            chapters = listOf(
                                SyncChapter(
                                    url = "/m1/ch1",
                                    name = "Ch 1",
                                    read = false,
                                    bookmark = false,
                                    lastPageRead = 4,
                                    chapterNumber = 1.0,
                                ),
                                SyncChapter(
                                    url = "/m1/ch2",
                                    name = "Ch 2",
                                    read = false,
                                    bookmark = false,
                                    lastPageRead = 0,
                                    chapterNumber = 2.0,
                                ),
                            ),
                            history = listOf(
                                // ch1 history rolled back to shorter duration & earlier readAt; ch2 history REMOVED
                                SyncHistory(
                                    chapterUrl = "/m1/ch1",
                                    readAtEpochMs = 1_700_000_050_000L,
                                    readDurationMs = 15_000L,
                                ),
                            ),
                            tracks = listOf(
                                // tracker 1 updated (rolled back chapter), tracker 2 REMOVED
                                SyncTrack(
                                    trackerId = 1L,
                                    remoteId = 101L,
                                    title = "M1",
                                    lastChapterRead = 5.0,
                                    totalChapters = 20L,
                                    status = 1L,
                                    score = 7.5,
                                ),
                            ),
                        ),
                        SyncManga(
                            sourceId = 1L,
                            url = "/manga/explicit-unfav",
                            title = "Explicit Unfavorited",
                            favorite = false,
                            favoriteAtEpochMs = null,
                        ),
                    ),
                    extensionStores = listOf(
                        SyncExtensionStore(
                            indexUrl = "https://keep.example/index.min.json",
                            name = "Keep Store Updated",
                            badgeLabel = "KU",
                            signingKey = "k",
                            contactWebsite = "https://keep.example",
                        ),
                    ),
                )

                env.syncRepository.applySnapshot(mergedSnapshot)

                // Categories reconciled (DeleteCat deleted, NewCat added, order & flags updated)
                val finalCats = env.categoryRepository.getAll().filterNot { it.isSystemCategory }
                finalCats.map { Triple(it.name, it.order, it.flags) } shouldContainExactly listOf(
                    Triple("NewCat", 0L, 5L),
                    Triple("KeepCat", 1L, 7L),
                )

                // Manga 1 user fields, categories, scanlators updated
                val updatedM1 = env.mangaRepository.getMangaByUrlAndSourceId("/manga/1", 1L).shouldNotBeNull()
                updatedM1.favorite shouldBe true
                updatedM1.viewerFlags shouldBe 1L
                updatedM1.chapterFlags shouldBe 2L
                updatedM1.notes shouldBe "Updated notes"
                env.categoryRepository.getCategoriesByMangaId(updatedM1.id).map { it.name }
                    .shouldContainExactly(listOf("NewCat"))
                env.mangaRepository.getExcludedScanlators(updatedM1.id) shouldContainExactlyInAnyOrder listOf(
                    "KeepScan",
                    "AddedScan",
                )

                // Chapters rolled back to unread, unbookmarked, lower lastPageRead
                val updatedCh1 = env.chapterRepository
                    .getChapterByUrlAndMangaId("/m1/ch1", updatedM1.id)
                    .shouldNotBeNull()
                updatedCh1.read shouldBe false
                updatedCh1.bookmark shouldBe false
                updatedCh1.lastPageRead shouldBe 4

                val updatedCh2 = env.chapterRepository
                    .getChapterByUrlAndMangaId("/m1/ch2", updatedM1.id)
                    .shouldNotBeNull()
                updatedCh2.read shouldBe false
                updatedCh2.bookmark shouldBe false
                updatedCh2.lastPageRead shouldBe 0

                // History exact update + removal of ch2 history
                val finalHistory = env.historyRepository.getHistoryByMangaId(updatedM1.id)
                finalHistory shouldHaveSize 1
                finalHistory.single().chapterId shouldBe updatedCh1.id
                finalHistory.single().readAt shouldBe Instant.fromEpochMilliseconds(1_700_000_050_000L)
                finalHistory.single().readDuration shouldBe 15_000L

                // Tracks exact update + removal of tracker 2
                val finalTracks = env.trackRepository.getTracksByMangaId(updatedM1.id)
                finalTracks shouldHaveSize 1
                finalTracks.single().trackerId shouldBe 1L
                finalTracks.single().lastChapterRead shouldBe 5.0
                finalTracks.single().score shouldBe 7.5

                // Absent manga unfavorited without deleting cached metadata
                val absentManga = env.mangaRepository
                    .getMangaByUrlAndSourceId("/manga/absent-unfav", 1L)
                    .shouldNotBeNull()
                absentManga.favorite shouldBe false
                absentManga.favoriteAt.shouldBeNull()
                absentManga.author shouldBe "Preserved Author"

                // Explicit favorite=false manga unfavorited
                val explicitUnfav = env.mangaRepository
                    .getMangaByUrlAndSourceId("/manga/explicit-unfav", 1L)
                    .shouldNotBeNull()
                explicitUnfav.favorite shouldBe false
                explicitUnfav.favoriteAt.shouldBeNull()

                // Extension store removed & kept store updated
                val finalStores = env.extensionStoreRepository.getAll()
                finalStores shouldHaveSize 1
                finalStores.single().indexUrl shouldBe "https://keep.example/index.min.json"
                finalStores.single().name shouldBe "Keep Store Updated"
            }
        }

    @Test
    fun `applySnapshot updates shared content and language preferences without touching unrelated app preferences`() =
        runTest {
            val env = createTestEnv(
                dbName = "prefs.db",
                prefsName = "prefs.json",
            )
            env.use {
                val unrelatedString = env.preferenceStore.getString("unrelated_theme_key", "default")
                val unrelatedBool = env.preferenceStore.getBoolean("unrelated_incognito", false)
                unrelatedString.set("midnight_dusk")
                unrelatedBool.set(true)

                hideHentaiPreference(env.preferenceStore).set(true)
                hideViolencePreference(env.preferenceStore).set(false)
                languagePriorityPreference(env.preferenceStore).set(listOf("en"))

                env.syncRepository.applySnapshot(
                    SyncSnapshot(
                        deviceId = "dev-2",
                        createdAtEpochMs = 1_700_000_000_000L,
                        sharedPreferences = SyncSharedPreferences(
                            hideHentai = false,
                            hideViolence = true,
                            languagePriority = listOf("pt-BR", "es", "en"),
                        ),
                    ),
                )

                hideHentaiPreference(env.preferenceStore).get() shouldBe false
                hideViolencePreference(env.preferenceStore).get() shouldBe true
                languagePriorityPreference(env.preferenceStore).get() shouldContainExactly listOf("pt-BR", "es", "en")

                // Unrelated preferences untouched
                unrelatedString.get() shouldBe "midnight_dusk"
                unrelatedBool.get() shouldBe true
            }
        }

    @Test
    fun `export - apply - export round-trip produces semantically identical snapshots`() = runTest {
        val envA = createTestEnv(
            dbName = "roundtrip-a.db",
            prefsName = "roundtrip-a-prefs.json",
            installedSources = mapOf(
                100L to StubSource(id = 100L, lang = "en", name = "MangaDex"),
            ),
        )
        val envB = createTestEnv(
            dbName = "roundtrip-b.db",
            prefsName = "roundtrip-b-prefs.json",
        )
        envA.use {
            envB.use {
                // Populate envA
                envA.categoryRepository.insert(NewCategory(name = "Favorites", flags = 3L))
                envA.categoryRepository.insert(NewCategory(name = "Plan to Read", flags = 0L))
                val cats = envA.categoryRepository.getAll()
                    .filterNot { it.isSystemCategory }
                    .associateBy { it.name }

                envA.extensionStoreRepository.upsert(
                    ExtensionStore(
                        indexUrl = "https://store.example/index.min.json",
                        name = "Main Store",
                        badgeLabel = "MS",
                        signingKey = "sig",
                        contact = ExtensionStore.Contact("https://store.example", "https://discord.gg/ms"),
                        isLegacy = false,
                        extensionListUrl = "https://store.example/ext.json",
                        iconUrl = "https://store.example/icon.png",
                    ),
                )
                hideHentaiPreference(envA.preferenceStore).set(false)
                hideViolencePreference(envA.preferenceStore).set(true)
                languagePriorityPreference(envA.preferenceStore).set(listOf("pt-BR", "en", "ja"))

                val manga = envA.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 100L,
                            url = "/title/vagabond",
                            title = "Vagabond",
                            author = "Takehiko Inoue",
                            artist = "Takehiko Inoue",
                            description = "Samurai",
                            genre = listOf("Historical", "Seinen"),
                            status = 3L,
                            thumbnailUrl = "https://img.example/vagabond.jpg",
                            favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                            viewerFlags = 4L,
                            chapterFlags = 8L,
                            initialized = true,
                        ),
                    ),
                ).single()
                envA.mangaRepository.setMangaCategories(manga.id, listOf(cats.getValue("Favorites").id))
                envA.mangaRepository.setExcludedScanlators(manga.id, setOf("MTL"))
                val chs = envA.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = manga.id,
                            url = "/vagabond/ch-1",
                            name = "Ch 1",
                            read = true,
                            bookmark = true,
                            lastPageRead = 22,
                            chapterNumber = 1.0,
                            scanlator = "Viz",
                            sourceOrder = 0L,
                            dateFetch = Instant.fromEpochMilliseconds(1_700_000_111_000L),
                            dateUpload = Instant.fromEpochMilliseconds(1_600_000_000_000L),
                        ),
                    ),
                    updated = emptyList(),
                )
                envA.historyRepository.upsertHistory(
                    HistoryUpdate(chs.single().id, Instant.fromEpochMilliseconds(1_700_000_222_000L), 33_000L),
                )
                envA.trackRepository.upsert(
                    Track(
                        id = 0L,
                        mangaId = manga.id,
                        trackerId = 1L,
                        remoteId = 656L,
                        libraryId = 12L,
                        title = "Vagabond",
                        lastChapterRead = 1.0,
                        totalChapters = 327L,
                        status = 1L,
                        score = 10.0,
                        remoteUrl = "https://myanimelist.net/manga/656",
                        startDate = Instant.fromEpochMilliseconds(1_690_000_000_000L),
                        finishDate = null,
                        private = false,
                    ),
                )

                val exportedFromA = envA.syncRepository.exportSnapshot(
                    deviceId = "device-a",
                    createdAtEpochMs = 1_700_100_000_000L,
                    appVersion = "1.0.0",
                )

                envB.syncRepository.applySnapshot(exportedFromA)

                val exportedFromB = envB.syncRepository.exportSnapshot(
                    deviceId = "device-b",
                    createdAtEpochMs = 1_700_200_000_000L,
                    appVersion = "1.0.0",
                )

                exportedFromB.copy(deviceId = "", createdAtEpochMs = 0L, appVersion = "") shouldBe
                    exportedFromA.copy(deviceId = "", createdAtEpochMs = 0L, appVersion = "")
            }
        }
    }

    @Test
    fun `applySnapshot rolls back database changes and leaves preferences untouched when transaction fails`() =
        runTest {
            val env = createTestEnv(
                dbName = "rollback.db",
                prefsName = "rollback-prefs.json",
                failExtensionStoreUpsert = true,
            )
            env.use {
                env.categoryRepository.insert(NewCategory(name = "ExistingCategory", flags = 0L))
                hideHentaiPreference(env.preferenceStore).set(true)

                val failingSnapshot = SyncSnapshot(
                    deviceId = "dev-fail",
                    createdAtEpochMs = 1_700_000_000_000L,
                    categories = listOf(SyncCategory(name = "ShouldRollBack", order = 0L, flags = 1L)),
                    extensionStores = listOf(
                        SyncExtensionStore(
                            indexUrl = "https://boom.example/index.min.json",
                            name = "Boom",
                        ),
                    ),
                    sharedPreferences = SyncSharedPreferences(
                        hideHentai = false,
                        hideViolence = true,
                        languagePriority = listOf("ja"),
                    ),
                )

                shouldThrow<IllegalStateException> {
                    env.syncRepository.applySnapshot(failingSnapshot)
                }

                val categoriesAfterFailure = env.categoryRepository.getAll().filterNot { it.isSystemCategory }
                categoriesAfterFailure.map { it.name } shouldContainExactly listOf("ExistingCategory")
                hideHentaiPreference(env.preferenceStore).get() shouldBe true
            }
        }

    @Test
    fun `applySnapshot normalizes colliding category orders and clears empty category and scanlator sets`() = runTest {
        val env = createTestEnv(
            dbName = "edge-cases.db",
            prefsName = "edge-cases-prefs.json",
        )
        env.use {
            env.categoryRepository.insert(NewCategory(name = "Alpha", flags = 0L))
            val alphaId = env.categoryRepository.getAll().single { it.name == "Alpha" }.id
            val manga = env.mangaRepository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = 1L,
                        url = "/manga/clear-sets",
                        title = "Clear Sets",
                        favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                    ),
                ),
            ).single()
            env.mangaRepository.setMangaCategories(manga.id, listOf(alphaId))
            env.mangaRepository.setExcludedScanlators(manga.id, setOf("GroupA"))

            env.syncRepository.applySnapshot(
                SyncSnapshot(
                    deviceId = "dev-merge",
                    createdAtEpochMs = 1_700_100_000_000L,
                    categories = listOf(
                        SyncCategory(name = "Beta", order = 0L, flags = 0L),
                        SyncCategory(name = "Alpha", order = 0L, flags = 0L),
                    ),
                    mangas = listOf(
                        SyncManga(
                            sourceId = 1L,
                            url = "/manga/clear-sets",
                            title = "Clear Sets",
                            favorite = true,
                            favoriteAtEpochMs = 1_700_000_000_000L,
                            categoryNames = emptyList(),
                            excludedScanlators = emptyList(),
                        ),
                    ),
                ),
            )

            val categories = env.categoryRepository.getAll().filterNot { it.isSystemCategory }
            categories.map { it.name to it.order } shouldContainExactly listOf(
                "Alpha" to 0L,
                "Beta" to 1L,
            )
            env.categoryRepository.getCategoriesByMangaId(manga.id) shouldHaveSize 0
            env.mangaRepository.getExcludedScanlators(manga.id) shouldHaveSize 0
        }
    }

    @Test
    fun `applySnapshot clears absent favorited-and-read and read-non-favorite mangas without resurrecting on export`() =
        runTest {
            val env = createTestEnv(
                dbName = "absent-read-clear.db",
                prefsName = "absent-read-clear-prefs.json",
            )
            env.use {
                env.categoryRepository.insert(NewCategory(name = "Action", flags = 0L))
                val actionId = env.categoryRepository.getAll().single { it.name == "Action" }.id

                // Absent favorited-and-read manga with categories, scanlators, history, and track
                val favReadManga = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 1L,
                            url = "/manga/absent-fav-read",
                            title = "Absent Fav Read",
                            author = "Cached Author",
                            favoriteAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                        ),
                    ),
                ).single()
                env.mangaRepository.setMangaCategories(favReadManga.id, listOf(actionId))
                env.mangaRepository.setExcludedScanlators(favReadManga.id, setOf("BadGroup"))
                val favChapter = env.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = favReadManga.id,
                            url = "/absent-fav/ch1",
                            name = "Chapter 1",
                            read = true,
                            bookmark = true,
                            lastPageRead = 14,
                            chapterNumber = 1.0,
                        ),
                    ),
                    updated = emptyList(),
                ).single()
                env.historyRepository.upsertHistory(
                    HistoryUpdate(
                        chapterId = favChapter.id,
                        readAt = Instant.fromEpochMilliseconds(1_700_000_100_000L),
                        sessionReadDuration = 25_000L,
                    ),
                )
                env.trackRepository.upsert(
                    Track(
                        id = 0L,
                        mangaId = favReadManga.id,
                        trackerId = 1L,
                        remoteId = 555L,
                        libraryId = null,
                        title = "Absent Fav Read",
                        lastChapterRead = 1.0,
                        totalChapters = 10L,
                        status = 1L,
                        score = 8.0,
                        remoteUrl = "",
                        startDate = null,
                        finishDate = null,
                        private = false,
                    ),
                )

                // Absent read-non-favorite manga with read chapter and history
                val readNonFavManga = env.mangaRepository.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 1L,
                            url = "/manga/absent-nonfav-read",
                            title = "Absent NonFav Read",
                            author = "Other Cached Author",
                            favoriteAt = null,
                        ),
                    ),
                ).single()
                val nonFavChapter = env.chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = listOf(
                        Chapter.create().copy(
                            mangaId = readNonFavManga.id,
                            url = "/absent-nonfav/ch1",
                            name = "Chapter 1",
                            read = true,
                            bookmark = true,
                            lastPageRead = 9,
                            chapterNumber = 1.0,
                        ),
                    ),
                    updated = emptyList(),
                ).single()
                env.historyRepository.upsertHistory(
                    HistoryUpdate(
                        chapterId = nonFavChapter.id,
                        readAt = Instant.fromEpochMilliseconds(1_700_000_200_000L),
                        sessionReadDuration = 10_000L,
                    ),
                )

                // Apply snapshot that keeps the Action category but omits both mangas
                env.syncRepository.applySnapshot(
                    SyncSnapshot(
                        deviceId = "dev-remote",
                        createdAtEpochMs = 1_700_500_000_000L,
                        categories = listOf(SyncCategory(name = "Action", order = 0L, flags = 0L)),
                        mangas = emptyList(),
                    ),
                )

                // Cached manga & chapter rows remain, but user state is cleared
                val clearedFav = env.mangaRepository
                    .getMangaByUrlAndSourceId("/manga/absent-fav-read", 1L)
                    .shouldNotBeNull()
                clearedFav.favorite shouldBe false
                clearedFav.favoriteAt.shouldBeNull()
                clearedFav.author shouldBe "Cached Author"
                env.categoryRepository.getCategoriesByMangaId(clearedFav.id) shouldHaveSize 0
                env.mangaRepository.getExcludedScanlators(clearedFav.id) shouldHaveSize 0
                env.trackRepository.getTracksByMangaId(clearedFav.id) shouldHaveSize 0
                env.historyRepository.getHistoryByMangaId(clearedFav.id) shouldHaveSize 0
                val clearedFavCh = env.chapterRepository
                    .getChapterByUrlAndMangaId("/absent-fav/ch1", clearedFav.id)
                    .shouldNotBeNull()
                clearedFavCh.read shouldBe false
                clearedFavCh.bookmark shouldBe false
                clearedFavCh.lastPageRead shouldBe 0

                val clearedNonFav = env.mangaRepository
                    .getMangaByUrlAndSourceId("/manga/absent-nonfav-read", 1L)
                    .shouldNotBeNull()
                clearedNonFav.favorite shouldBe false
                clearedNonFav.author shouldBe "Other Cached Author"
                env.historyRepository.getHistoryByMangaId(clearedNonFav.id) shouldHaveSize 0
                val clearedNonFavCh = env.chapterRepository
                    .getChapterByUrlAndMangaId("/absent-nonfav/ch1", clearedNonFav.id)
                    .shouldNotBeNull()
                clearedNonFavCh.read shouldBe false
                clearedNonFavCh.bookmark shouldBe false
                clearedNonFavCh.lastPageRead shouldBe 0

                // Subsequent exportSnapshot must NOT resurrect either manga
                val reexported = env.syncRepository.exportSnapshot(
                    deviceId = "dev-local",
                    createdAtEpochMs = 1_700_600_000_000L,
                    appVersion = "1.0.0",
                )
                reexported.mangas shouldHaveSize 0
            }
        }

    private fun createTestEnv(
        dbName: String,
        prefsName: String,
        installedSources: Map<Long, Source> = emptyMap(),
        failExtensionStoreUpsert: Boolean = false,
    ): TestEnv {
        val dbPath = tempDir.resolve(dbName).toAbsolutePath().toString()
        lateinit var driver: SqlDriver
        val databaseRepository = DatabaseRepositoryImpl(lazy { driver })
        driver = createJvmSqlDriver(dbPath, databaseRepository)
        val database = DatabaseBindings.providesDatabase(driver)

        val mangaRepository = MangaRepositoryImpl(database)
        val chapterRepository = ChapterRepositoryImpl(database)
        val categoryRepository = CategoryRepositoryImpl(database)
        val historyRepository = HistoryRepositoryImpl(database)
        val trackRepository = TrackRepositoryImpl(database)
        val stubSourceRepository = StubSourceRepositoryImpl(database)
        val extensionStoreRepository = TestExtensionStoreRepository(database, failExtensionStoreUpsert)
        val sourceManager = FakeSourceManager(installedSources)
        val preferenceStore = JvmPreferenceStore(tempDir.resolve(prefsName).toOkioPath())

        val syncRepository = SyncRepositoryImpl(
            database = database,
            mangaRepository = mangaRepository,
            chapterRepository = chapterRepository,
            categoryRepository = categoryRepository,
            historyRepository = historyRepository,
            trackRepository = trackRepository,
            extensionStoreRepository = extensionStoreRepository,
            stubSourceRepository = stubSourceRepository,
            sourceManager = sourceManager,
            preferenceStore = preferenceStore,
        )

        return TestEnv(
            driver = driver,
            database = database,
            mangaRepository = mangaRepository,
            chapterRepository = chapterRepository,
            categoryRepository = categoryRepository,
            historyRepository = historyRepository,
            trackRepository = trackRepository,
            stubSourceRepository = stubSourceRepository,
            extensionStoreRepository = extensionStoreRepository,
            preferenceStore = preferenceStore,
            syncRepository = syncRepository,
        )
    }

    private class TestEnv(
        private val driver: SqlDriver,
        val database: Database,
        val mangaRepository: MangaRepositoryImpl,
        val chapterRepository: ChapterRepositoryImpl,
        val categoryRepository: CategoryRepositoryImpl,
        val historyRepository: HistoryRepositoryImpl,
        val trackRepository: TrackRepositoryImpl,
        val stubSourceRepository: StubSourceRepositoryImpl,
        val extensionStoreRepository: ExtensionStoreRepository,
        val preferenceStore: JvmPreferenceStore,
        val syncRepository: SyncRepositoryImpl,
    ) : AutoCloseable {
        override fun close() {
            driver.close()
        }
    }

    private class FakeSourceManager(
        private val sourcesById: Map<Long, Source>,
    ) : SourceManager {
        override val sources: Flow<List<Source>> = emptyFlow()
        override suspend fun get(sourceKey: Long): Source? = sourcesById[sourceKey]
        override suspend fun getOrStub(sourceKey: Long): Source =
            sourcesById[sourceKey] ?: StubSource(sourceKey, "", "")

        override suspend fun getAll(): List<Source> = sourcesById.values.toList()
        override suspend fun getOnlineSources(): List<CatalogueSource> = emptyList()
        override suspend fun getStubSources(): List<StubSource> = emptyList()
    }

    private class TestExtensionStoreRepository(
        private val database: Database,
        private val failOnUpsert: Boolean = false,
    ) : ExtensionStoreRepository {
        override suspend fun insert(indexUrl: String): Result<Unit> = Result.success(Unit)
        override suspend fun insertFromPreference(indexUrl: String, name: String) = Unit
        override suspend fun upsert(store: ExtensionStore) {
            if (failOnUpsert) error("Simulated extension store failure")
            database.extension_storeQueries.upsert(
                indexUrl = store.indexUrl,
                name = store.name,
                badgeLabel = store.badgeLabel,
                signingKey = store.signingKey,
                contactWebsite = store.contact.website,
                contactDiscord = store.contact.discord,
                isLegacy = store.isLegacy,
                extensionListUrl = store.extensionListUrl,
                iconUrl = store.iconUrl,
            )
        }

        override suspend fun refreshAll() = Unit
        override suspend fun fetchExtensions(): List<Extension.Available> = emptyList()
        override suspend fun getAll(): List<ExtensionStore> {
            return database.extension_storeQueries.getAll {
                    indexUrl,
                    name,
                    badgeLabel,
                    signingKey,
                    contactWebsite,
                    contactDiscord,
                    isLegacy,
                    extensionListUrl,
                    iconUrl,
                ->
                ExtensionStore(
                    indexUrl = indexUrl,
                    name = name,
                    badgeLabel = badgeLabel,
                    signingKey = signingKey,
                    contact = ExtensionStore.Contact(contactWebsite, contactDiscord),
                    isLegacy = isLegacy,
                    extensionListUrl = extensionListUrl,
                    iconUrl = iconUrl,
                )
            }.awaitAsList()
        }

        override fun getAllAsFlow(): Flow<List<ExtensionStore>> = emptyFlow()
        override fun getCountAsFlow(): Flow<Long> = emptyFlow()
        override suspend fun remove(indexUrl: String) {
            database.extension_storeQueries.delete(indexUrl)
        }
    }
}
