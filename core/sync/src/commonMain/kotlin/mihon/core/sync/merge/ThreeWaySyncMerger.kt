package mihon.core.sync.merge

import mihon.domain.sync.model.SyncCategory
import mihon.domain.sync.model.SyncChapter
import mihon.domain.sync.model.SyncExtensionStore
import mihon.domain.sync.model.SyncHistory
import mihon.domain.sync.model.SyncManga
import mihon.domain.sync.model.SyncSharedPreferences
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.model.SyncTrack

data class MergeOutcome(
    val merged: SyncSnapshot,
    val hasLocalDestructiveChanges: Boolean,
    val needsLocalApply: Boolean,
    val needsRemoteUpload: Boolean,
)

/**
 * Pure 3-way merge engine for [SyncSnapshot].
 *
 * When [base] is null (first sync), merges [local] and [remote] additively.
 * When [base] is present, propagates additions, edits, and deletions from whichever side diverged,
 * resolving simultaneous conflicts by chapter read timestamp or newer snapshot timestamp.
 */
class ThreeWaySyncMerger {

    fun merge(
        base: SyncSnapshot?,
        local: SyncSnapshot,
        remote: SyncSnapshot,
        mergedDeviceId: String,
        nowEpochMs: Long,
        appVersion: String,
    ): MergeOutcome {
        val canonicalBase = base?.canonicalized()
        val canonicalLocal = local.canonicalized()
        val canonicalRemote = remote.canonicalized()
        val remoteIsNewer = canonicalRemote.createdAtEpochMs > canonicalLocal.createdAtEpochMs

        val mergedCategories = mergeCategories(canonicalBase, canonicalLocal, canonicalRemote, remoteIsNewer)
        val mergedCategoryNames = mergedCategories.mapTo(hashSetOf()) { it.name }
        // Prune only categories that existed in base and were deleted by the merge so fixtures omitting
        // top-level categories keep their manga categoryNames intact.
        val deletedCategoryNames = canonicalBase?.categories
            ?.mapTo(hashSetOf()) { it.name }
            ?.minus(mergedCategoryNames)
            .orEmpty()

        val mergedMangas = mergeMangas(
            base = canonicalBase,
            local = canonicalLocal,
            remote = canonicalRemote,
            remoteIsNewer = remoteIsNewer,
            deletedCategoryNames = deletedCategoryNames,
        )
        val mergedSources = mergeSources(canonicalBase, canonicalLocal, canonicalRemote, remoteIsNewer)
        val mergedStores = mergeExtensionStores(canonicalBase, canonicalLocal, canonicalRemote, remoteIsNewer)
        val mergedPrefs = mergeSharedPreferences(
            base = canonicalBase?.sharedPreferences,
            local = canonicalLocal.sharedPreferences,
            remote = canonicalRemote.sharedPreferences,
            remoteIsNewer = remoteIsNewer,
        )

        val merged = SyncSnapshot(
            deviceId = mergedDeviceId,
            createdAtEpochMs = nowEpochMs,
            appVersion = appVersion,
            categories = mergedCategories,
            mangas = mergedMangas,
            sources = mergedSources,
            extensionStores = mergedStores,
            sharedPreferences = mergedPrefs,
        )

        return MergeOutcome(
            merged = merged,
            hasLocalDestructiveChanges = hasLocalDestructiveChanges(canonicalLocal, merged),
            needsLocalApply = !merged.semanticallyEquals(canonicalLocal),
            needsRemoteUpload = !merged.semanticallyEquals(canonicalRemote),
        )
    }

    private fun mergeCategories(
        base: SyncSnapshot?,
        local: SyncSnapshot,
        remote: SyncSnapshot,
        remoteIsNewer: Boolean,
    ): List<SyncCategory> {
        val localByName = local.categories.associateBy { it.name }
        val remoteByName = remote.categories.associateBy { it.name }
        val baseByName = base?.categories?.associateBy { it.name }

        val allNames = linkedSetOf<String>().apply {
            baseByName?.keys?.let(::addAll)
            addAll(localByName.keys)
            addAll(remoteByName.keys)
        }

        return allNames
            .mapNotNull { name ->
                val l = localByName[name]
                val r = remoteByName[name]
                if (baseByName == null) {
                    mergeFirstSyncEntry(l, r, remoteIsNewer)
                } else {
                    pickThreeWay(baseByName[name], l, r, remoteIsNewer)
                }
            }
            .sortedBy { it.name }
    }

    private fun mergeExtensionStores(
        base: SyncSnapshot?,
        local: SyncSnapshot,
        remote: SyncSnapshot,
        remoteIsNewer: Boolean,
    ): List<SyncExtensionStore> {
        val localByUrl = local.extensionStores.associateBy { it.indexUrl }
        val remoteByUrl = remote.extensionStores.associateBy { it.indexUrl }
        val baseByUrl = base?.extensionStores?.associateBy { it.indexUrl }

        val allUrls = linkedSetOf<String>().apply {
            baseByUrl?.keys?.let(::addAll)
            addAll(localByUrl.keys)
            addAll(remoteByUrl.keys)
        }

        return allUrls
            .mapNotNull { url ->
                val l = localByUrl[url]
                val r = remoteByUrl[url]
                if (baseByUrl == null) {
                    mergeFirstSyncEntry(l, r, remoteIsNewer)
                } else {
                    pickThreeWay(baseByUrl[url], l, r, remoteIsNewer)
                }
            }
            .sortedBy { it.indexUrl }
    }

    private fun mergeSources(
        base: SyncSnapshot?,
        local: SyncSnapshot,
        remote: SyncSnapshot,
        remoteIsNewer: Boolean,
    ): Map<Long, String> {
        val allIds = linkedSetOf<Long>().apply {
            base?.sources?.keys?.let(::addAll)
            addAll(local.sources.keys)
            addAll(remote.sources.keys)
        }

        return allIds
            .sorted()
            .mapNotNull { id ->
                val l = local.sources[id]
                val r = remote.sources[id]
                val resolved = if (base == null) {
                    pickNonBlankNullable(l, r, remoteIsNewer)
                } else {
                    pickThreeWay(base.sources[id], l, r, remoteIsNewer)
                }
                resolved?.let { id to it }
            }
            .toMap(LinkedHashMap())
    }

    private fun mergeSharedPreferences(
        base: SyncSharedPreferences?,
        local: SyncSharedPreferences,
        remote: SyncSharedPreferences,
        remoteIsNewer: Boolean,
    ): SyncSharedPreferences {
        if (base == null) {
            val defaults = SyncSharedPreferences()
            val hideHentai = if (local.hideHentai == defaults.hideHentai && remote.hideHentai != defaults.hideHentai) {
                remote.hideHentai
            } else {
                local.hideHentai
            }
            val hideViolence =
                if (local.hideViolence == defaults.hideViolence && remote.hideViolence != defaults.hideViolence) {
                    remote.hideViolence
                } else {
                    local.hideViolence
                }
            val languagePriority = (local.languagePriority + remote.languagePriority).distinct()
            val hiddenFromShelf = mergeHiddenFromShelfFirstSync(local.hiddenFromShelf, remote.hiddenFromShelf)
            return SyncSharedPreferences(
                hideHentai = hideHentai,
                hideViolence = hideViolence,
                languagePriority = languagePriority,
                hiddenFromShelf = hiddenFromShelf,
            )
        }

        return SyncSharedPreferences(
            hideHentai = pickThreeWay(base.hideHentai, local.hideHentai, remote.hideHentai, remoteIsNewer),
            hideViolence = pickThreeWay(base.hideViolence, local.hideViolence, remote.hideViolence, remoteIsNewer),
            languagePriority = pickThreeWay(
                base.languagePriority,
                local.languagePriority,
                remote.languagePriority,
                remoteIsNewer,
            ),
            hiddenFromShelf = mergeHiddenFromShelf(
                base.hiddenFromShelf,
                local.hiddenFromShelf,
                remote.hiddenFromShelf,
            ),
        )
    }

    private fun mergeHiddenFromShelfFirstSync(
        local: Map<String, Long>,
        remote: Map<String, Long>,
    ): Map<String, Long> {
        val merged = LinkedHashMap<String, Long>()
        for (key in local.keys + remote.keys) {
            val localValue = local[key]
            val remoteValue = remote[key]
            merged[key] = when {
                localValue == null -> remoteValue ?: continue
                remoteValue == null -> localValue
                else -> maxOf(localValue, remoteValue)
            }
        }
        return merged
    }

    private fun mergeHiddenFromShelf(
        base: Map<String, Long>,
        local: Map<String, Long>,
        remote: Map<String, Long>,
    ): Map<String, Long> {
        val merged = LinkedHashMap<String, Long>()
        val allKeys = linkedSetOf<String>().apply {
            addAll(base.keys)
            addAll(local.keys)
            addAll(remote.keys)
        }
        for (key in allKeys) {
            val baseValue = base[key]
            val localValue = local[key]
            val remoteValue = remote[key]
            val resolved = when {
                localValue == remoteValue -> localValue
                localValue == baseValue -> remoteValue
                remoteValue == baseValue -> localValue
                localValue != null && remoteValue != null -> maxOf(localValue, remoteValue)
                // Prefer a newer hide over a concurrent undo; otherwise let the undo win.
                localValue != null && (baseValue == null || localValue > baseValue) -> localValue
                remoteValue != null && (baseValue == null || remoteValue > baseValue) -> remoteValue
                else -> null
            }
            if (resolved != null) {
                merged[key] = resolved
            }
        }
        return merged
    }

    private fun mergeMangas(
        base: SyncSnapshot?,
        local: SyncSnapshot,
        remote: SyncSnapshot,
        remoteIsNewer: Boolean,
        deletedCategoryNames: Set<String>,
    ): List<SyncManga> {
        val localByKey = local.mangas.associateBy { it.key() }
        val remoteByKey = remote.mangas.associateBy { it.key() }
        val baseByKey = base?.mangas?.associateBy { it.key() }

        val allKeys = linkedSetOf<MangaKey>().apply {
            baseByKey?.keys?.let(::addAll)
            addAll(localByKey.keys)
            addAll(remoteByKey.keys)
        }

        return allKeys
            .mapNotNull { key ->
                val l = localByKey[key]
                val r = remoteByKey[key]
                val mergedManga = if (baseByKey == null) {
                    when {
                        l != null && r == null -> l
                        l == null && r != null -> r
                        l != null && r != null -> mergeMangaFirstSync(l, r, remoteIsNewer)
                        else -> null
                    }
                } else {
                    val b = baseByKey[key]
                    when {
                        l == b && r == b -> b
                        l != b && r == b -> l
                        l == b && r != b -> r
                        l == r -> l
                        l == null -> if (remoteIsNewer) r else null
                        r == null -> if (remoteIsNewer) null else l
                        else -> mergeMangaThreeWay(
                            base = b ?: SyncManga(sourceId = key.sourceId, url = key.url),
                            local = l,
                            remote = r,
                            remoteIsNewer = remoteIsNewer,
                        )
                    }
                }
                mergedManga?.let { manga ->
                    if (deletedCategoryNames.isEmpty()) {
                        manga
                    } else {
                        manga.copy(categoryNames = manga.categoryNames.filterNot { it in deletedCategoryNames })
                    }
                }
            }
            .sortedWith(compareBy<SyncManga>({ it.sourceId }, { it.url }))
    }

    private fun mergeMangaFirstSync(
        local: SyncManga,
        remote: SyncManga,
        remoteIsNewer: Boolean,
    ): SyncManga {
        val favorite = local.favorite || remote.favorite
        return SyncManga(
            sourceId = local.sourceId,
            url = local.url,
            title = pickNonBlank(local.title, remote.title, remoteIsNewer),
            favorite = favorite,
            favoriteAtEpochMs = earliestNonNull(local.favoriteAtEpochMs, remote.favoriteAtEpochMs),
            artist = pickNonBlankNullable(local.artist, remote.artist, remoteIsNewer),
            author = pickNonBlankNullable(local.author, remote.author, remoteIsNewer),
            description = pickNonBlankNullable(local.description, remote.description, remoteIsNewer),
            genre = (local.genre + remote.genre).distinct().sorted(),
            status = pickNonZero(local.status, remote.status, remoteIsNewer),
            thumbnailUrl = pickNonBlankNullable(local.thumbnailUrl, remote.thumbnailUrl, remoteIsNewer),
            viewerFlags = pickNonZero(local.viewerFlags, remote.viewerFlags, remoteIsNewer),
            chapterFlags = pickNonZero(local.chapterFlags, remote.chapterFlags, remoteIsNewer),
            notes = pickNonBlank(local.notes, remote.notes, remoteIsNewer),
            categoryNames = (local.categoryNames + remote.categoryNames).distinct().sorted(),
            excludedScanlators = (local.excludedScanlators + remote.excludedScanlators).distinct().sorted(),
            chapters = mergeChaptersFirstSync(local.chapters, remote.chapters, remoteIsNewer),
            history = mergeHistoryFirstSync(local.history, remote.history),
            tracks = mergeTracksFirstSync(local.tracks, remote.tracks, remoteIsNewer),
        )
    }

    private fun mergeMangaThreeWay(
        base: SyncManga,
        local: SyncManga,
        remote: SyncManga,
        remoteIsNewer: Boolean,
    ): SyncManga {
        val mergedFavorite = pickThreeWay(base.favorite, local.favorite, remote.favorite, remoteIsNewer)
        val mergedFavoriteAt = when {
            mergedFavorite && local.favorite && remote.favorite ->
                earliestNonNull(local.favoriteAtEpochMs, remote.favoriteAtEpochMs)
            mergedFavorite && local.favorite -> local.favoriteAtEpochMs
            mergedFavorite -> remote.favoriteAtEpochMs
            else -> pickThreeWay(
                base.favoriteAtEpochMs,
                local.favoriteAtEpochMs,
                remote.favoriteAtEpochMs,
                remoteIsNewer,
            )
        }

        val localHistoryByUrl = local.history.associateBy { it.chapterUrl }
        val remoteHistoryByUrl = remote.history.associateBy { it.chapterUrl }

        return SyncManga(
            sourceId = local.sourceId,
            url = local.url,
            title = pickThreeWay(base.title, local.title, remote.title, remoteIsNewer),
            favorite = mergedFavorite,
            favoriteAtEpochMs = mergedFavoriteAt,
            artist = pickThreeWay(base.artist, local.artist, remote.artist, remoteIsNewer),
            author = pickThreeWay(base.author, local.author, remote.author, remoteIsNewer),
            description = pickThreeWay(base.description, local.description, remote.description, remoteIsNewer),
            genre = pickThreeWay(base.genre, local.genre, remote.genre, remoteIsNewer),
            status = pickThreeWay(base.status, local.status, remote.status, remoteIsNewer),
            thumbnailUrl = pickThreeWay(base.thumbnailUrl, local.thumbnailUrl, remote.thumbnailUrl, remoteIsNewer),
            viewerFlags = pickThreeWay(base.viewerFlags, local.viewerFlags, remote.viewerFlags, remoteIsNewer),
            chapterFlags = pickThreeWay(base.chapterFlags, local.chapterFlags, remote.chapterFlags, remoteIsNewer),
            notes = pickThreeWay(base.notes, local.notes, remote.notes, remoteIsNewer),
            categoryNames = pickThreeWay(base.categoryNames, local.categoryNames, remote.categoryNames, remoteIsNewer),
            excludedScanlators = pickThreeWay(
                base.excludedScanlators,
                local.excludedScanlators,
                remote.excludedScanlators,
                remoteIsNewer,
            ),
            chapters = mergeChaptersThreeWay(
                base = base.chapters,
                local = local.chapters,
                remote = remote.chapters,
                localHistoryByUrl = localHistoryByUrl,
                remoteHistoryByUrl = remoteHistoryByUrl,
                remoteIsNewer = remoteIsNewer,
            ),
            history = mergeHistoryThreeWay(base.history, local.history, remote.history, remoteIsNewer),
            tracks = mergeTracksThreeWay(base.tracks, local.tracks, remote.tracks, remoteIsNewer),
        )
    }

    private fun mergeChaptersFirstSync(
        local: List<SyncChapter>,
        remote: List<SyncChapter>,
        remoteIsNewer: Boolean,
    ): List<SyncChapter> {
        val localByUrl = local.associateBy { it.url }
        val remoteByUrl = remote.associateBy { it.url }
        val allUrls = linkedSetOf<String>().apply {
            addAll(localByUrl.keys)
            addAll(remoteByUrl.keys)
        }

        return allUrls
            .mapNotNull { url ->
                val l = localByUrl[url]
                val r = remoteByUrl[url]
                when {
                    l != null && r == null -> l
                    l == null && r != null -> r
                    l != null && r != null -> SyncChapter(
                        url = url,
                        name = pickNonBlank(l.name, r.name, remoteIsNewer),
                        read = l.read || r.read,
                        bookmark = l.bookmark || r.bookmark,
                        lastPageRead = maxOf(l.lastPageRead, r.lastPageRead),
                        chapterNumber = pickNonDefaultChapterNumber(l.chapterNumber, r.chapterNumber, remoteIsNewer),
                        scanlator = pickNonBlankNullable(l.scanlator, r.scanlator, remoteIsNewer),
                        sourceOrder = pickNonZero(l.sourceOrder, r.sourceOrder, remoteIsNewer),
                        dateFetchEpochMs = maxOf(l.dateFetchEpochMs, r.dateFetchEpochMs),
                        dateUploadEpochMs = latestNonNull(l.dateUploadEpochMs, r.dateUploadEpochMs),
                    )
                    else -> null
                }
            }
            .sortedBy { it.url }
    }

    private fun mergeChaptersThreeWay(
        base: List<SyncChapter>,
        local: List<SyncChapter>,
        remote: List<SyncChapter>,
        localHistoryByUrl: Map<String, SyncHistory>,
        remoteHistoryByUrl: Map<String, SyncHistory>,
        remoteIsNewer: Boolean,
    ): List<SyncChapter> {
        val baseByUrl = base.associateBy { it.url }
        val localByUrl = local.associateBy { it.url }
        val remoteByUrl = remote.associateBy { it.url }
        val allUrls = linkedSetOf<String>().apply {
            addAll(baseByUrl.keys)
            addAll(localByUrl.keys)
            addAll(remoteByUrl.keys)
        }

        return allUrls
            .mapNotNull { url ->
                val b = baseByUrl[url]
                val l = localByUrl[url]
                val r = remoteByUrl[url]
                when {
                    l == b && r == b -> b
                    l != b && r == b -> l
                    l == b && r != b -> r
                    l == r -> l
                    l == null -> if (remoteIsNewer) r else null
                    r == null -> if (remoteIsNewer) null else l
                    else -> mergeConflictingChapter(
                        base = b,
                        local = l,
                        remote = r,
                        localReadAt = localHistoryByUrl[url]?.readAtEpochMs,
                        remoteReadAt = remoteHistoryByUrl[url]?.readAtEpochMs,
                        remoteIsNewer = remoteIsNewer,
                    )
                }
            }
            .sortedBy { it.url }
    }

    private fun mergeConflictingChapter(
        base: SyncChapter?,
        local: SyncChapter,
        remote: SyncChapter,
        localReadAt: Long?,
        remoteReadAt: Long?,
        remoteIsNewer: Boolean,
    ): SyncChapter {
        val localProgress = ChapterProgress(local.read, local.bookmark, local.lastPageRead)
        val remoteProgress = ChapterProgress(remote.read, remote.bookmark, remote.lastPageRead)
        val baseProgress = base?.let { ChapterProgress(it.read, it.bookmark, it.lastPageRead) }

        val mergedProgress = when {
            baseProgress != null && localProgress == baseProgress && remoteProgress == baseProgress -> baseProgress
            baseProgress != null && localProgress != baseProgress && remoteProgress == baseProgress -> localProgress
            baseProgress != null && localProgress == baseProgress && remoteProgress != baseProgress -> remoteProgress
            localProgress == remoteProgress -> localProgress
            localReadAt == remoteReadAt -> ChapterProgress(
                read = local.read || remote.read,
                bookmark = local.bookmark || remote.bookmark,
                lastPageRead = maxOf(local.lastPageRead, remote.lastPageRead),
            )
            localReadAt != null && (remoteReadAt == null || localReadAt > remoteReadAt) -> localProgress
            else -> remoteProgress
        }

        return if (base != null) {
            SyncChapter(
                url = local.url,
                name = pickThreeWay(base.name, local.name, remote.name, remoteIsNewer),
                read = mergedProgress.read,
                bookmark = mergedProgress.bookmark,
                lastPageRead = mergedProgress.lastPageRead,
                chapterNumber = pickThreeWay(
                    base.chapterNumber,
                    local.chapterNumber,
                    remote.chapterNumber,
                    remoteIsNewer,
                ),
                scanlator = pickThreeWay(base.scanlator, local.scanlator, remote.scanlator, remoteIsNewer),
                sourceOrder = pickThreeWay(base.sourceOrder, local.sourceOrder, remote.sourceOrder, remoteIsNewer),
                dateFetchEpochMs = pickThreeWay(
                    base.dateFetchEpochMs,
                    local.dateFetchEpochMs,
                    remote.dateFetchEpochMs,
                    remoteIsNewer,
                ),
                dateUploadEpochMs = pickThreeWay(
                    base.dateUploadEpochMs,
                    local.dateUploadEpochMs,
                    remote.dateUploadEpochMs,
                    remoteIsNewer,
                ),
            )
        } else {
            SyncChapter(
                url = local.url,
                name = pickNonBlank(local.name, remote.name, remoteIsNewer),
                read = mergedProgress.read,
                bookmark = mergedProgress.bookmark,
                lastPageRead = mergedProgress.lastPageRead,
                chapterNumber = pickNonDefaultChapterNumber(local.chapterNumber, remote.chapterNumber, remoteIsNewer),
                scanlator = pickNonBlankNullable(local.scanlator, remote.scanlator, remoteIsNewer),
                sourceOrder = pickNonZero(local.sourceOrder, remote.sourceOrder, remoteIsNewer),
                dateFetchEpochMs = maxOf(local.dateFetchEpochMs, remote.dateFetchEpochMs),
                dateUploadEpochMs = latestNonNull(local.dateUploadEpochMs, remote.dateUploadEpochMs),
            )
        }
    }

    private fun mergeHistoryFirstSync(
        local: List<SyncHistory>,
        remote: List<SyncHistory>,
    ): List<SyncHistory> {
        val localByUrl = local.associateBy { it.chapterUrl }
        val remoteByUrl = remote.associateBy { it.chapterUrl }
        val allUrls = linkedSetOf<String>().apply {
            addAll(localByUrl.keys)
            addAll(remoteByUrl.keys)
        }

        return allUrls
            .mapNotNull { url ->
                val l = localByUrl[url]
                val r = remoteByUrl[url]
                when {
                    l != null && r == null -> l
                    l == null && r != null -> r
                    l != null && r != null -> SyncHistory(
                        chapterUrl = url,
                        readAtEpochMs = latestNonNull(l.readAtEpochMs, r.readAtEpochMs),
                        readDurationMs = maxOf(l.readDurationMs, r.readDurationMs),
                    )
                    else -> null
                }
            }
            .sortedBy { it.chapterUrl }
    }

    private fun mergeHistoryThreeWay(
        base: List<SyncHistory>,
        local: List<SyncHistory>,
        remote: List<SyncHistory>,
        remoteIsNewer: Boolean,
    ): List<SyncHistory> {
        val baseByUrl = base.associateBy { it.chapterUrl }
        val localByUrl = local.associateBy { it.chapterUrl }
        val remoteByUrl = remote.associateBy { it.chapterUrl }
        val allUrls = linkedSetOf<String>().apply {
            addAll(baseByUrl.keys)
            addAll(localByUrl.keys)
            addAll(remoteByUrl.keys)
        }

        return allUrls
            .mapNotNull { url ->
                val b = baseByUrl[url]
                val l = localByUrl[url]
                val r = remoteByUrl[url]
                when {
                    l == b && r == b -> b
                    l != b && r == b -> l
                    l == b && r != b -> r
                    l == r -> l
                    l != null && r != null -> SyncHistory(
                        chapterUrl = url,
                        readAtEpochMs = latestNonNull(l.readAtEpochMs, r.readAtEpochMs),
                        readDurationMs = maxOf(l.readDurationMs, r.readDurationMs),
                    )
                    l == null && r != null -> {
                        if (isReadNewerThan(r.readAtEpochMs, b?.readAtEpochMs) || remoteIsNewer) r else null
                    }
                    l != null && r == null -> {
                        if (isReadNewerThan(l.readAtEpochMs, b?.readAtEpochMs) || !remoteIsNewer) l else null
                    }
                    else -> null
                }
            }
            .sortedBy { it.chapterUrl }
    }

    private fun mergeTracksFirstSync(
        local: List<SyncTrack>,
        remote: List<SyncTrack>,
        remoteIsNewer: Boolean,
    ): List<SyncTrack> {
        val localByTrackerId = local.associateBy { it.trackerId }
        val remoteByTrackerId = remote.associateBy { it.trackerId }
        val allTrackerIds = linkedSetOf<Long>().apply {
            addAll(localByTrackerId.keys)
            addAll(remoteByTrackerId.keys)
        }

        return allTrackerIds
            .mapNotNull { trackerId ->
                val l = localByTrackerId[trackerId]
                val r = remoteByTrackerId[trackerId]
                when {
                    l != null && r == null -> l
                    l == null && r != null -> r
                    l != null && r != null -> resolveTrackConflict(l, r, remoteIsNewer)
                    else -> null
                }
            }
            .sortedBy { it.trackerId }
    }

    private fun mergeTracksThreeWay(
        base: List<SyncTrack>,
        local: List<SyncTrack>,
        remote: List<SyncTrack>,
        remoteIsNewer: Boolean,
    ): List<SyncTrack> {
        val baseByTrackerId = base.associateBy { it.trackerId }
        val localByTrackerId = local.associateBy { it.trackerId }
        val remoteByTrackerId = remote.associateBy { it.trackerId }
        val allTrackerIds = linkedSetOf<Long>().apply {
            addAll(baseByTrackerId.keys)
            addAll(localByTrackerId.keys)
            addAll(remoteByTrackerId.keys)
        }

        return allTrackerIds
            .mapNotNull { trackerId ->
                val b = baseByTrackerId[trackerId]
                val l = localByTrackerId[trackerId]
                val r = remoteByTrackerId[trackerId]
                when {
                    l == b && r == b -> b
                    l != b && r == b -> l
                    l == b && r != b -> r
                    l == r -> l
                    l == null -> if (remoteIsNewer) r else null
                    r == null -> if (remoteIsNewer) null else l
                    else -> resolveTrackConflict(l, r, remoteIsNewer)
                }
            }
            .sortedBy { it.trackerId }
    }

    private fun resolveTrackConflict(
        local: SyncTrack,
        remote: SyncTrack,
        remoteIsNewer: Boolean,
    ): SyncTrack = when {
        local.lastChapterRead > remote.lastChapterRead -> local
        remote.lastChapterRead > local.lastChapterRead -> remote
        remoteIsNewer -> remote
        else -> local
    }

    private fun hasLocalDestructiveChanges(
        local: SyncSnapshot,
        merged: SyncSnapshot,
    ): Boolean {
        val mergedCategoryNames = merged.categories.mapTo(hashSetOf()) { it.name }
        if (local.categories.any { it.name !in mergedCategoryNames }) {
            return true
        }

        val mergedStoreUrls = merged.extensionStores.mapTo(hashSetOf()) { it.indexUrl }
        if (local.extensionStores.any { it.indexUrl !in mergedStoreUrls }) {
            return true
        }

        val mergedMangasByKey = merged.mangas.associateBy { it.key() }
        for (localManga in local.mangas) {
            val mergedManga = mergedMangasByKey[localManga.key()]
            if (localManga.favorite && (mergedManga == null || !mergedManga.favorite)) {
                return true
            }

            val mergedChaptersByUrl = mergedManga?.chapters?.associateBy { it.url }.orEmpty()
            for (localChapter in localManga.chapters) {
                val mergedChapter = mergedChaptersByUrl[localChapter.url]
                if (localChapter.read && (mergedChapter == null || !mergedChapter.read)) {
                    return true
                }
                if (localChapter.bookmark && (mergedChapter == null || !mergedChapter.bookmark)) {
                    return true
                }
                val reducedPage = localChapter.lastPageRead > 0 &&
                    (mergedChapter == null || mergedChapter.lastPageRead < localChapter.lastPageRead)
                if (reducedPage) {
                    return true
                }
            }
        }

        return false
    }

    private fun <T> mergeFirstSyncEntry(local: T?, remote: T?, remoteIsNewer: Boolean): T? = when {
        local != null && remote == null -> local
        local == null && remote != null -> remote
        local == remote -> local
        remoteIsNewer -> remote
        else -> local
    }

    private fun <T> pickThreeWay(base: T, local: T, remote: T, remoteIsNewer: Boolean): T = when {
        local == base && remote == base -> base
        local != base && remote == base -> local
        local == base && remote != base -> remote
        local == remote -> local
        remoteIsNewer -> remote
        else -> local
    }

    private fun pickNonBlank(local: String, remote: String, remoteIsNewer: Boolean): String = when {
        local.isBlank() && remote.isNotBlank() -> remote
        local.isNotBlank() && remote.isBlank() -> local
        local == remote -> local
        remoteIsNewer -> remote
        else -> local
    }

    private fun pickNonBlankNullable(local: String?, remote: String?, remoteIsNewer: Boolean): String? = when {
        local.isNullOrBlank() && !remote.isNullOrBlank() -> remote
        !local.isNullOrBlank() && remote.isNullOrBlank() -> local
        local == remote -> local
        remoteIsNewer -> remote
        else -> local
    }

    private fun pickNonZero(local: Long, remote: Long, remoteIsNewer: Boolean): Long = when {
        local == 0L && remote != 0L -> remote
        local != 0L && remote == 0L -> local
        local == remote -> local
        remoteIsNewer -> remote
        else -> local
    }

    private fun pickNonDefaultChapterNumber(local: Double, remote: Double, remoteIsNewer: Boolean): Double = when {
        local == -1.0 && remote != -1.0 -> remote
        local != -1.0 && remote == -1.0 -> local
        local == remote -> local
        remoteIsNewer -> remote
        else -> local
    }

    private fun earliestNonNull(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        else -> minOf(a, b)
    }

    private fun latestNonNull(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        else -> maxOf(a, b)
    }

    private fun isReadNewerThan(candidateReadAt: Long?, baseReadAt: Long?): Boolean {
        if (candidateReadAt == null) return false
        return baseReadAt == null || candidateReadAt > baseReadAt
    }

    private fun SyncSnapshot.canonicalized(): SyncSnapshot = copy(
        categories = categories.sortedBy { it.name },
        mangas = mangas
            .map { it.canonicalized() }
            .sortedWith(compareBy<SyncManga>({ it.sourceId }, { it.url })),
        sources = sources.entries
            .sortedBy { it.key }
            .associateTo(LinkedHashMap()) { it.key to it.value },
        extensionStores = extensionStores.sortedBy { it.indexUrl },
        sharedPreferences = sharedPreferences.copy(
            languagePriority = sharedPreferences.languagePriority.distinct(),
            hiddenFromShelf = sharedPreferences.hiddenFromShelf.entries
                .sortedBy { it.key }
                .associateTo(LinkedHashMap()) { it.key to it.value },
        ),
    )

    private fun SyncManga.canonicalized(): SyncManga = copy(
        genre = genre.distinct().sorted(),
        categoryNames = categoryNames.distinct().sorted(),
        excludedScanlators = excludedScanlators.distinct().sorted(),
        chapters = chapters.sortedBy { it.url },
        history = history.sortedBy { it.chapterUrl },
        tracks = tracks.sortedBy { it.trackerId },
    )

    private fun SyncSnapshot.semanticallyEquals(other: SyncSnapshot): Boolean {
        return copy(deviceId = "", createdAtEpochMs = 0L, appVersion = "") ==
            other.copy(deviceId = "", createdAtEpochMs = 0L, appVersion = "")
    }

    private fun SyncManga.key(): MangaKey = MangaKey(sourceId, url)

    private data class MangaKey(val sourceId: Long, val url: String)

    private data class ChapterProgress(
        val read: Boolean,
        val bookmark: Boolean,
        val lastPageRead: Int,
    )
}
