package mihon.domain.discover

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.model.Chapter

data class HomeItem(
    val mangaId: Long,
    val title: String,
    val coverUrl: String?,
    val shelfKey: String? = null,
    val lastReadAtEpochMs: Long? = null,
)

/** Stable cross-device key identifying a manga on the home shelf. */
fun shelfKey(sourceId: Long, url: String): String = "$sourceId|$url"

fun hiddenFromShelfPreference(preferenceStore: PreferenceStore): Preference<Map<String, Long>> {
    return preferenceStore.getObjectFromString(
        key = "desktop_hidden_from_shelf",
        defaultValue = emptyMap(),
        serializer = ::serializeHiddenFromShelf,
        deserializer = ::deserializeHiddenFromShelf,
    )
}

internal fun serializeHiddenFromShelf(entries: Map<String, Long>): String {
    return entries.entries
        .sortedBy { it.key }
        .joinToString("\n") { (key, hiddenAt) -> "$hiddenAt\t$key" }
}

internal fun deserializeHiddenFromShelf(saved: String): Map<String, Long> {
    return buildMap {
        saved.lineSequence().forEach { line ->
            val tabIndex = line.indexOf('\t')
            if (tabIndex <= 0 || tabIndex >= line.lastIndex) return@forEach
            val hiddenAt = line.substring(0, tabIndex).toLongOrNull() ?: return@forEach
            val key = line.substring(tabIndex + 1)
            if (key.isNotEmpty()) put(key, hiddenAt)
        }
    }
}

fun mergeHomeItems(
    recentlyRead: List<HomeItem>,
    library: List<HomeItem>,
    limit: Int,
    hiddenFromShelf: Map<String, Long> = emptyMap(),
): List<HomeItem> {
    return (recentlyRead + library)
        .distinctBy { it.mangaId }
        .filterNot { it.isHiddenFromShelf(hiddenFromShelf) }
        .take(limit)
}

private fun HomeItem.isHiddenFromShelf(hiddenFromShelf: Map<String, Long>): Boolean {
    val key = shelfKey ?: return false
    val hiddenAt = hiddenFromShelf[key] ?: return false
    val lastReadAt = lastReadAtEpochMs ?: return true
    return lastReadAt <= hiddenAt
}

/** The chapter "continue reading" should open: the last opened one, or what follows it once finished. */
fun resolveResumeChapter(chapters: List<Chapter>, lastOpenedId: Long?): Chapter? {
    // Sources list the newest chapter first, so reading order is descending source order.
    val readingOrder = chapters.sortedByDescending { it.sourceOrder }
    val lastOpenedIndex = readingOrder.indexOfFirst { it.id == lastOpenedId }
    if (lastOpenedIndex < 0) {
        return readingOrder.firstOrNull { !it.read } ?: readingOrder.firstOrNull()
    }

    return readingOrder.drop(lastOpenedIndex).firstOrNull { !it.read }
        ?: readingOrder[lastOpenedIndex]
}
