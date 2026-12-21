@file:OptIn(ExperimentalSerializationApi::class)

package mihon.domain.sync.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

@Serializable
data class SyncSnapshot(
    @ProtoNumber(1) val deviceId: String,
    @ProtoNumber(2) val createdAtEpochMs: Long,
    @ProtoNumber(3) val appVersion: String = "",
    @ProtoNumber(4) val categories: List<SyncCategory> = emptyList(),
    @ProtoNumber(5) val mangas: List<SyncManga> = emptyList(),
    @ProtoNumber(6) val sources: Map<Long, String> = emptyMap(),
    @ProtoNumber(7) val extensionStores: List<SyncExtensionStore> = emptyList(),
    @ProtoNumber(8) val sharedPreferences: SyncSharedPreferences = SyncSharedPreferences(),
)

@Serializable
data class SyncCategory(
    @ProtoNumber(1) val name: String,
    @ProtoNumber(2) val order: Long = 0L,
    @ProtoNumber(3) val flags: Long = 0L,
)

@Serializable
data class SyncManga(
    @ProtoNumber(1) val sourceId: Long,
    @ProtoNumber(2) val url: String,
    @ProtoNumber(3) val title: String = "",
    @ProtoNumber(4) val favorite: Boolean = false,
    @ProtoNumber(5) val favoriteAtEpochMs: Long? = null,
    @ProtoNumber(6) val artist: String? = null,
    @ProtoNumber(7) val author: String? = null,
    @ProtoNumber(8) val description: String? = null,
    @ProtoNumber(9) val genre: List<String> = emptyList(),
    @ProtoNumber(10) val status: Long = 0L,
    @ProtoNumber(11) val thumbnailUrl: String? = null,
    @ProtoNumber(12) val viewerFlags: Long = 0L,
    @ProtoNumber(13) val chapterFlags: Long = 0L,
    @ProtoNumber(14) val notes: String = "",
    @ProtoNumber(15) val categoryNames: List<String> = emptyList(),
    @ProtoNumber(16) val excludedScanlators: List<String> = emptyList(),
    @ProtoNumber(17) val chapters: List<SyncChapter> = emptyList(),
    @ProtoNumber(18) val history: List<SyncHistory> = emptyList(),
    @ProtoNumber(19) val tracks: List<SyncTrack> = emptyList(),
)

@Serializable
data class SyncChapter(
    @ProtoNumber(1) val url: String,
    @ProtoNumber(2) val name: String = "",
    @ProtoNumber(3) val read: Boolean = false,
    @ProtoNumber(4) val bookmark: Boolean = false,
    @ProtoNumber(5) val lastPageRead: Int = 0,
    @ProtoNumber(6) val chapterNumber: Double = -1.0,
    @ProtoNumber(7) val scanlator: String? = null,
    @ProtoNumber(8) val sourceOrder: Long = 0L,
    @ProtoNumber(9) val dateFetchEpochMs: Long = 0L,
    @ProtoNumber(10) val dateUploadEpochMs: Long? = null,
)

@Serializable
data class SyncHistory(
    @ProtoNumber(1) val chapterUrl: String,
    @ProtoNumber(2) val readAtEpochMs: Long? = null,
    @ProtoNumber(3) val readDurationMs: Long = 0L,
)

@Serializable
data class SyncTrack(
    @ProtoNumber(1) val trackerId: Long,
    @ProtoNumber(2) val remoteId: Long,
    @ProtoNumber(3) val libraryId: Long? = null,
    @ProtoNumber(4) val title: String = "",
    @ProtoNumber(5) val lastChapterRead: Double = 0.0,
    @ProtoNumber(6) val totalChapters: Long = 0L,
    @ProtoNumber(7) val status: Long = 0L,
    @ProtoNumber(8) val score: Double = 0.0,
    @ProtoNumber(9) val remoteUrl: String = "",
    @ProtoNumber(10) val startDateEpochMs: Long? = null,
    @ProtoNumber(11) val finishDateEpochMs: Long? = null,
    @ProtoNumber(12) val isPrivate: Boolean = false,
)

@Serializable
data class SyncExtensionStore(
    @ProtoNumber(1) val indexUrl: String,
    @ProtoNumber(2) val name: String,
    @ProtoNumber(3) val badgeLabel: String = "",
    @ProtoNumber(4) val signingKey: String = "",
    @ProtoNumber(5) val contactWebsite: String = "",
    @ProtoNumber(6) val contactDiscord: String? = null,
    @ProtoNumber(7) val isLegacy: Boolean = false,
    @ProtoNumber(8) val extensionListUrl: String? = null,
    @ProtoNumber(9) val iconUrl: String? = null,
)

@Serializable
data class SyncSharedPreferences(
    @ProtoNumber(1) val hideHentai: Boolean = true,
    @ProtoNumber(2) val hideViolence: Boolean = false,
    @ProtoNumber(3) val languagePriority: List<String> = emptyList(),
    @ProtoNumber(4) val hiddenFromShelf: Map<String, Long> = emptyMap(),
)

fun SyncSnapshot.isEmpty(): Boolean {
    if (categories.isNotEmpty() || extensionStores.isNotEmpty()) {
        return false
    }
    return mangas.none { manga ->
        manga.favorite ||
            manga.chapters.any { it.read || it.bookmark || it.lastPageRead > 0 } ||
            manga.history.isNotEmpty()
    }
}
