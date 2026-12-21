package mihon.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import mihon.core.common.extensions.EMPTY
import mihon.domain.discover.hiddenFromShelfPreference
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
import mihon.domain.sync.repository.SyncRepository
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.Database
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.repository.TrackRepository
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class SyncRepositoryImpl(
    private val database: Database,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val categoryRepository: CategoryRepository,
    private val historyRepository: HistoryRepository,
    private val trackRepository: TrackRepository,
    private val extensionStoreRepository: ExtensionStoreRepository,
    private val stubSourceRepository: StubSourceRepository,
    private val sourceManager: SourceManager,
    private val preferenceStore: PreferenceStore,
) : SyncRepository {

    override suspend fun exportSnapshot(
        deviceId: String,
        createdAtEpochMs: Long,
        appVersion: String,
    ): SyncSnapshot {
        val dbExport = database.transactionWithResult {
            val categories = categoryRepository.getAll()
                .filterNot(Category::isSystemCategory)
                .sortedWith(compareBy<Category>({ it.order }, { it.name }))
                .map { category ->
                    SyncCategory(
                        name = category.name,
                        order = category.order,
                        flags = category.flags,
                    )
                }

            val mangas = (mangaRepository.getFavorites() + mangaRepository.getReadMangaNotInLibrary())
                .distinctBy { it.source to it.url }
                .sortedWith(compareBy<Manga>({ it.source }, { it.url }))

            val exportedMangas = mangas.chunked(EXPORT_CHUNK_SIZE).flatMap { chunk ->
                exportMangaChunk(chunk)
            }

            val sourceIds = mangas.map { it.source }.distinct().sorted()
            val stubSourceNames = linkedMapOf<Long, String>()
            for (sourceId in sourceIds) {
                val stubName = stubSourceRepository.getStubSource(sourceId)?.name?.takeIf { it.isNotBlank() }
                if (stubName != null) {
                    stubSourceNames[sourceId] = stubName
                }
            }

            val extensionStores = extensionStoreRepository.getAll()
                .sortedBy { it.indexUrl }
                .map { store ->
                    SyncExtensionStore(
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

            DbExportResult(
                categories = categories,
                mangas = exportedMangas,
                sourceIds = sourceIds,
                stubSourceNames = stubSourceNames,
                extensionStores = extensionStores,
            )
        }

        val sources = linkedMapOf<Long, String>()
        for (sourceId in dbExport.sourceIds) {
            val sourceName = sourceManager.get(sourceId)?.name?.takeIf { it.isNotBlank() }
                ?: dbExport.stubSourceNames[sourceId]
            if (sourceName != null) {
                sources[sourceId] = sourceName
            }
        }

        val sharedPreferences = SyncSharedPreferences(
            hideHentai = hideHentaiPreference(preferenceStore).get(),
            hideViolence = hideViolencePreference(preferenceStore).get(),
            languagePriority = languagePriorityPreference(preferenceStore).get(),
            hiddenFromShelf = hiddenFromShelfPreference(preferenceStore).get(),
        )

        return SyncSnapshot(
            deviceId = deviceId,
            createdAtEpochMs = createdAtEpochMs,
            appVersion = appVersion,
            categories = dbExport.categories,
            mangas = dbExport.mangas,
            sources = sources,
            extensionStores = dbExport.extensionStores,
            sharedPreferences = sharedPreferences,
        )
    }

    override suspend fun applySnapshot(snapshot: SyncSnapshot) {
        val stubSourcesToUpsert = snapshot.sources.entries
            .filter { (sourceId, name) ->
                name.isNotBlank() && sourceManager.get(sourceId) == null
            }

        database.transaction {
            val categoryIdByName = reconcileCategories(snapshot.categories)

            for ((sourceId, name) in stubSourcesToUpsert) {
                val existingLang = stubSourceRepository.getStubSource(sourceId)?.lang.orEmpty()
                stubSourceRepository.upsertStubSource(id = sourceId, lang = existingLang, name = name)
            }

            reconcileExtensionStores(snapshot.extensionStores)
            reconcileMangas(snapshot.mangas, categoryIdByName)
        }

        // Apply preferences only after the DB transaction commits so a rollback leaves prefs intact
        hideHentaiPreference(preferenceStore).set(snapshot.sharedPreferences.hideHentai)
        hideViolencePreference(preferenceStore).set(snapshot.sharedPreferences.hideViolence)
        languagePriorityPreference(preferenceStore).set(snapshot.sharedPreferences.languagePriority)
        hiddenFromShelfPreference(preferenceStore).set(snapshot.sharedPreferences.hiddenFromShelf)
    }

    private suspend fun exportMangaChunk(mangas: List<Manga>): List<SyncManga> {
        val mangaIds = mangas.map { it.id }
        val chaptersByMangaId = chapterRepository.getChaptersByMangaIds(mangaIds)
        val categoriesByMangaId = categoryRepository.getCategoriesByMangaIds(mangaIds)
        val historyByMangaId = historyRepository.getHistoryByMangaIds(mangaIds)
        val tracksByMangaId = trackRepository.getTracksByMangaIds(mangaIds)
        val excludedScanlatorsByMangaId = mangaRepository.getExcludedScanlatorsByMangaIds(mangaIds)

        return mangas.map { manga ->
            val chapters = chaptersByMangaId[manga.id].orEmpty().sortedBy { it.url }
            val chapterUrlById = chapters.associate { it.id to it.url }

            val syncChapters = chapters.map { chapter ->
                SyncChapter(
                    url = chapter.url,
                    name = chapter.name,
                    read = chapter.read,
                    bookmark = chapter.bookmark,
                    lastPageRead = chapter.lastPageRead,
                    chapterNumber = chapter.chapterNumber,
                    scanlator = chapter.scanlator,
                    sourceOrder = chapter.sourceOrder,
                    dateFetchEpochMs = chapter.dateFetch.toEpochMilliseconds(),
                    dateUploadEpochMs = chapter.dateUpload?.toEpochMilliseconds(),
                )
            }

            val syncHistory = historyByMangaId[manga.id].orEmpty()
                .mapNotNull { history ->
                    val chapterUrl = chapterUrlById[history.chapterId] ?: return@mapNotNull null
                    SyncHistory(
                        chapterUrl = chapterUrl,
                        readAtEpochMs = history.readAt?.toEpochMilliseconds(),
                        readDurationMs = history.readDuration,
                    )
                }
                .sortedBy { it.chapterUrl }

            val syncTracks = tracksByMangaId[manga.id].orEmpty()
                .sortedWith(compareBy({ it.trackerId }, { it.remoteId }))
                .map { track ->
                    SyncTrack(
                        trackerId = track.trackerId,
                        remoteId = track.remoteId,
                        libraryId = track.libraryId,
                        title = track.title,
                        lastChapterRead = track.lastChapterRead,
                        totalChapters = track.totalChapters,
                        status = track.status,
                        score = track.score,
                        remoteUrl = track.remoteUrl,
                        startDateEpochMs = track.startDate?.toEpochMilliseconds(),
                        finishDateEpochMs = track.finishDate?.toEpochMilliseconds(),
                        isPrivate = track.private,
                    )
                }

            val categoryNames = categoriesByMangaId[manga.id].orEmpty()
                .filterNot(Category::isSystemCategory)
                .map { it.name }
                .distinct()
                .sorted()

            val excludedScanlators = excludedScanlatorsByMangaId[manga.id].orEmpty()
                .distinct()
                .sorted()

            SyncManga(
                sourceId = manga.source,
                url = manga.url,
                title = manga.title,
                favorite = manga.favorite,
                favoriteAtEpochMs = manga.favoriteAt?.toEpochMilliseconds(),
                artist = manga.artist,
                author = manga.author,
                description = manga.description,
                genre = manga.genre.orEmpty(),
                status = manga.status,
                thumbnailUrl = manga.thumbnailUrl,
                viewerFlags = manga.viewerFlags,
                chapterFlags = manga.chapterFlags,
                notes = manga.notes,
                categoryNames = categoryNames,
                excludedScanlators = excludedScanlators,
                chapters = syncChapters,
                history = syncHistory,
                tracks = syncTracks,
            )
        }
    }

    private suspend fun reconcileCategories(snapshotCategories: List<SyncCategory>): Map<String, Long> {
        val orderedCategories = snapshotCategories
            .distinctBy { it.name }
            .sortedWith(compareBy<SyncCategory>({ it.order }, { it.name }))
        val targetNames = orderedCategories.mapTo(hashSetOf()) { it.name }

        val existingUserCategories = categoryRepository.getAll()
            .filterNot(Category::isSystemCategory)

        val keptByName = mutableMapOf<String, Category>()
        for (category in existingUserCategories) {
            if (category.name !in targetNames || category.name in keptByName) {
                categoryRepository.delete(category.id)
            } else {
                keptByName[category.name] = category
            }
        }

        for (syncCategory in orderedCategories) {
            val existing = keptByName[syncCategory.name]
            if (existing == null) {
                categoryRepository.insert(NewCategory(name = syncCategory.name, flags = syncCategory.flags))
            } else if (existing.flags != syncCategory.flags) {
                categoryRepository.updateFlags(existing.id, syncCategory.flags)
            }
        }

        val currentByName = categoryRepository.getAll()
            .filterNot(Category::isSystemCategory)
            .associateBy { it.name }

        if (orderedCategories.isNotEmpty()) {
            val targetOrders = orderedCategories.map { it.order }
            val preserveExactOrders = targetOrders.all { it >= 0L } &&
                targetOrders.distinct().size == targetOrders.size
            val orderedIds = orderedCategories.map { currentByName.getValue(it.name).id }

            // Move through negative positions below system category (-1) to avoid UNIQUE(order) collisions
            orderedIds.forEachIndexed { index, categoryId ->
                database.categoryQueries.updateOrder(order = -index - 2L, id = categoryId)
            }
            orderedCategories.forEachIndexed { index, syncCategory ->
                val categoryId = currentByName.getValue(syncCategory.name).id
                val finalOrder = if (preserveExactOrders) syncCategory.order else index.toLong()
                database.categoryQueries.updateOrder(order = finalOrder, id = categoryId)
            }
        }

        return currentByName.mapValues { (_, category) -> category.id }
    }

    private suspend fun reconcileExtensionStores(snapshotStores: List<SyncExtensionStore>) {
        val existingUrls = extensionStoreRepository.getAll().mapTo(hashSetOf()) { it.indexUrl }
        val targetStores = snapshotStores.distinctBy { it.indexUrl }
        val targetUrls = targetStores.mapTo(hashSetOf()) { it.indexUrl }

        for (store in targetStores) {
            extensionStoreRepository.upsert(
                ExtensionStore(
                    indexUrl = store.indexUrl,
                    name = store.name,
                    badgeLabel = store.badgeLabel,
                    signingKey = store.signingKey,
                    contact = ExtensionStore.Contact(
                        website = store.contactWebsite,
                        discord = store.contactDiscord,
                    ),
                    isLegacy = store.isLegacy,
                    extensionListUrl = store.extensionListUrl,
                    iconUrl = store.iconUrl,
                ),
            )
        }

        for (removedUrl in existingUrls - targetUrls) {
            extensionStoreRepository.remove(removedUrl)
        }
    }

    private suspend fun reconcileMangas(
        snapshotMangas: List<SyncManga>,
        categoryIdByName: Map<String, Long>,
    ) {
        val deduplicatedMangas = snapshotMangas.distinctBy { it.sourceId to it.url }
        val snapshotKeys = deduplicatedMangas.mapTo(hashSetOf()) { it.sourceId to it.url }

        val localTrackedMangas = (mangaRepository.getFavorites() + mangaRepository.getReadMangaNotInLibrary())
            .distinctBy { it.source to it.url }
        for (localManga in localTrackedMangas) {
            if ((localManga.source to localManga.url) !in snapshotKeys) {
                clearAbsentLocalManga(localManga)
            }
        }

        for (syncManga in deduplicatedMangas) {
            currentCoroutineContext().ensureActive()
            val mangaId = upsertManga(syncManga)
            reconcileMangaCategories(mangaId, syncManga.categoryNames, categoryIdByName)
            reconcileExcludedScanlators(mangaId, syncManga.excludedScanlators)
            val chapterIdByUrl = reconcileChapters(mangaId, syncManga.chapters)
            reconcileHistory(mangaId, syncManga.history, chapterIdByUrl)
            reconcileTracks(mangaId, syncManga.tracks)
        }
    }

    private suspend fun clearAbsentLocalManga(manga: Manga) {
        if (manga.favorite) {
            database.mangaQueries.update(
                userFavoriteAtSet = true,
                userFavoriteAt = null,
                userNotes = null,
                userReaderFlags = null,
                userChapterFlags = null,
                stateChapterLastUpdate = null,
                stateChapterNextUpdate = null,
                stateChapterFetchInterval = null,
                stateCoverLastModified = null,
                id = manga.id,
            )
        }
        database.manga_categoryQueries.deleteMangaCategoryByMangaId(manga.id)
        reconcileExcludedScanlators(manga.id, emptyList())
        for (chapter in chapterRepository.getChapterByMangaId(manga.id)) {
            if (chapter.read || chapter.bookmark || chapter.lastPageRead != 0) {
                database.chapterQueries.update(
                    userRead = false,
                    userBookmark = false,
                    userLastPageRead = 0,
                    stateDateFetch = null,
                    id = chapter.id,
                )
            }
        }
        reconcileHistory(manga.id, emptyList(), emptyMap())
        reconcileTracks(manga.id, emptyList())
    }

    private suspend fun upsertManga(syncManga: SyncManga): Long {
        val favoriteAtEpochMs = syncManga.favoriteAtEpochMs
        val favoriteAt = when {
            !syncManga.favorite -> null
            favoriteAtEpochMs != null -> Instant.fromEpochMilliseconds(favoriteAtEpochMs)
            else -> Manga.UNKNOWN_FAVORITE_AT
        }

        val dbManga = mangaRepository.getMangaByUrlAndSourceId(syncManga.url, syncManga.sourceId)
        if (dbManga == null) {
            return database.mangaQueries.insertReturningId(
                sourceId = syncManga.sourceId,
                remoteUrl = syncManga.url,
                remoteTitle = syncManga.title,
                remoteAuthor = syncManga.author,
                remoteArtist = syncManga.artist,
                remoteDescription = syncManga.description,
                remoteGenre = syncManga.genre.ifEmpty { null },
                remoteStatus = syncManga.status,
                remoteCover = syncManga.thumbnailUrl,
                remoteUpdateStrategy = UpdateStrategy.ALWAYS_UPDATE,
                remoteMemo = JsonObject.EMPTY,
                userFavoriteAt = favoriteAt,
                userNotes = syncManga.notes,
                userReaderFlags = syncManga.viewerFlags,
                userChapterFlags = syncManga.chapterFlags,
                stateChapterLastUpdate = null,
                stateChapterNextUpdate = null,
                stateChapterFetchInterval = 0L,
                stateCoverLastModified = null,
                stateInitialized = false,
            ).awaitAsOne()
        }

        database.mangaQueries.update(
            userFavoriteAtSet = true,
            userFavoriteAt = favoriteAt,
            userNotes = syncManga.notes,
            userReaderFlags = syncManga.viewerFlags,
            userChapterFlags = syncManga.chapterFlags,
            stateChapterLastUpdate = null,
            stateChapterNextUpdate = null,
            stateChapterFetchInterval = null,
            stateCoverLastModified = null,
            id = dbManga.id,
        )
        return dbManga.id
    }

    private suspend fun reconcileMangaCategories(
        mangaId: Long,
        categoryNames: List<String>,
        categoryIdByName: Map<String, Long>,
    ) {
        val categoryIds = categoryNames.mapNotNull { categoryIdByName[it] }.distinct()
        database.manga_categoryQueries.deleteMangaCategoryByMangaId(mangaId)
        for (categoryId in categoryIds) {
            database.manga_categoryQueries.insert(mangaId = mangaId, categoryId = categoryId)
        }
    }

    private suspend fun reconcileExcludedScanlators(
        mangaId: Long,
        excludedScanlators: List<String>,
    ) {
        val targetScanlators = excludedScanlators.toSet()
        val currentScanlators = database.excluded_scanlatorQueries
            .getExcludedScanlatorsByMangaId(mangaId)
            .awaitAsList()
            .toSet()

        for (added in targetScanlators - currentScanlators) {
            database.excluded_scanlatorQueries.insert(mangaId, added)
        }
        val removed = currentScanlators - targetScanlators
        if (removed.isNotEmpty()) {
            database.excluded_scanlatorQueries.remove(mangaId, removed)
        }
    }

    private suspend fun reconcileChapters(
        mangaId: Long,
        syncChapters: List<SyncChapter>,
    ): Map<String, Long> {
        val dbChaptersByUrl = chapterRepository.getChapterByMangaId(mangaId).associateBy { it.url }
        val chapterIdByUrl = dbChaptersByUrl.mapValuesTo(mutableMapOf()) { (_, chapter) -> chapter.id }

        for (syncChapter in syncChapters.distinctBy { it.url }) {
            val dbChapter = dbChaptersByUrl[syncChapter.url]
            if (dbChapter == null) {
                val insertedId = database.chapterQueries.insertReturningId(
                    mangaId = mangaId,
                    remoteUrl = syncChapter.url,
                    remoteName = syncChapter.name,
                    remoteScanlator = syncChapter.scanlator,
                    userRead = syncChapter.read,
                    userBookmark = syncChapter.bookmark,
                    userLastPageRead = syncChapter.lastPageRead,
                    remoteChapterNumber = syncChapter.chapterNumber,
                    remoteOrder = syncChapter.sourceOrder,
                    stateDateFetch = Instant.fromEpochMilliseconds(syncChapter.dateFetchEpochMs),
                    remoteDateUpload = syncChapter.dateUploadEpochMs?.let(Instant::fromEpochMilliseconds),
                    remoteMemo = JsonObject.EMPTY,
                ).awaitAsOneOrNull()
                if (insertedId != null) {
                    chapterIdByUrl[syncChapter.url] = insertedId
                }
            } else if (
                dbChapter.read != syncChapter.read ||
                dbChapter.bookmark != syncChapter.bookmark ||
                dbChapter.lastPageRead != syncChapter.lastPageRead
            ) {
                database.chapterQueries.update(
                    userRead = syncChapter.read,
                    userBookmark = syncChapter.bookmark,
                    userLastPageRead = syncChapter.lastPageRead,
                    stateDateFetch = null,
                    id = dbChapter.id,
                )
            }
        }

        return chapterIdByUrl
    }

    private suspend fun reconcileHistory(
        mangaId: Long,
        syncHistory: List<SyncHistory>,
        chapterIdByUrl: Map<String, Long>,
    ) {
        val dbHistoryByChapterId = database.historyQueries
            .getHistoryByMangaId(mangaId)
            .awaitAsList()
            .associateBy { it.chapter_id }

        val targetHistoryByChapterId = linkedMapOf<Long, SyncHistory>()
        for (entry in syncHistory) {
            val chapterId = chapterIdByUrl[entry.chapterUrl] ?: continue
            targetHistoryByChapterId[chapterId] = entry
        }

        for (removedChapterId in dbHistoryByChapterId.keys - targetHistoryByChapterId.keys) {
            database.historyQueries.deleteByChapterId(removedChapterId)
        }

        for ((chapterId, entry) in targetHistoryByChapterId) {
            val readAt = entry.readAtEpochMs?.let(Instant::fromEpochMilliseconds)
            val existing = dbHistoryByChapterId[chapterId]
            if (existing == null || existing.read_at != readAt || existing.read_duration != entry.readDurationMs) {
                database.historyQueries.upsertExact(
                    chapterId = chapterId,
                    readAt = readAt,
                    readDuration = entry.readDurationMs,
                )
            }
        }
    }

    private suspend fun reconcileTracks(
        mangaId: Long,
        syncTracks: List<SyncTrack>,
    ) {
        val dbTracksByTrackerId = trackRepository.getTracksByMangaId(mangaId).associateBy { it.trackerId }
        val targetTracks = syncTracks.distinctBy { it.trackerId }
        val targetTrackerIds = targetTracks.mapTo(hashSetOf()) { it.trackerId }

        for (removedTrackerId in dbTracksByTrackerId.keys - targetTrackerIds) {
            database.manga_trackQueries.delete(mangaId = mangaId, trackerId = removedTrackerId)
        }

        for (syncTrack in targetTracks) {
            database.manga_trackQueries.upsert(
                mangaId = mangaId,
                trackerId = syncTrack.trackerId,
                remoteId = syncTrack.remoteId,
                libraryId = syncTrack.libraryId,
                title = syncTrack.title,
                lastChapterRead = syncTrack.lastChapterRead,
                totalChapters = syncTrack.totalChapters,
                status = syncTrack.status,
                score = syncTrack.score,
                remoteUrl = syncTrack.remoteUrl,
                startDate = syncTrack.startDateEpochMs?.let(Instant::fromEpochMilliseconds),
                finishDate = syncTrack.finishDateEpochMs?.let(Instant::fromEpochMilliseconds),
                private = syncTrack.isPrivate,
            )
        }
    }

    private data class DbExportResult(
        val categories: List<SyncCategory>,
        val mangas: List<SyncManga>,
        val sourceIds: List<Long>,
        val stubSourceNames: Map<Long, String>,
        val extensionStores: List<SyncExtensionStore>,
    )

    private companion object {
        const val EXPORT_CHUNK_SIZE = 100
    }
}
