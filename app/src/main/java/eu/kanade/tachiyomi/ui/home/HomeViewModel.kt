package eu.kanade.tachiyomi.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.Json
import mihon.core.sync.SyncCoordinator
import mihon.domain.discover.ContentFilterConfig
import mihon.domain.discover.HomeRecommendationsState
import mihon.domain.discover.favoriteGenresPreference
import mihon.domain.discover.hiddenFromShelfPreference
import mihon.domain.discover.hideHentaiPreference
import mihon.domain.discover.hideViolencePreference
import mihon.domain.discover.languagePriorityPreference
import mihon.domain.discover.shelfKey
import mihon.domain.discover.sortedByLanguage
import mihon.domain.manga.model.toDomainManga
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal
import kotlin.time.Clock

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class HomeViewModel(
    getHistory: GetHistory,
    getLibraryManga: GetLibraryManga,
    sourceManager: SourceManager,
    preferenceStore: PreferenceStore,
    network: NetworkHelper,
    json: Json,
    private val chapterRepository: ChapterRepository,
    private val networkToLocalManga: NetworkToLocalManga,
    private val mangaRepository: MangaRepository,
    private val updateManga: UpdateManga,
    private val syncCoordinator: SyncCoordinator,
) : ViewModel() {

    /** Null until the first read from the database, so an empty shelf isn't shown while loading. */
    val history: StateFlow<List<HistoryWithRelations>?> = getHistory.subscribe("")
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val library: StateFlow<List<LibraryManga>?> = getLibraryManga.subscribe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val sources: StateFlow<List<Source>> = sourceManager.sources
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val languagePriorityPreference = languagePriorityPreference(preferenceStore)
    val hideHentaiPreference = hideHentaiPreference(preferenceStore)
    val hideViolencePreference = hideViolencePreference(preferenceStore)
    val favoriteGenresPreference = favoriteGenresPreference(preferenceStore)
    val hiddenFromShelfPreference = hiddenFromShelfPreference(preferenceStore)

    val recommendations = HomeRecommendationsState(network.client, json, viewModelScope)

    fun chapters(mangaId: Long): Flow<List<Chapter>> = flow {
        emitAll(chapterRepository.getChapterByMangaIdAsFlow(mangaId))
    }

    /** Resolves stable shelf keys for history entries that are not currently in the library. */
    suspend fun getShelfKeys(mangaIds: Set<Long>): Map<Long, String> {
        return buildMap {
            for (mangaId in mangaIds) {
                try {
                    val manga = mangaRepository.getMangaById(mangaId)
                    put(mangaId, shelfKey(manga.source, manga.url))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Leave unresolved so a deleted or missing entry simply stays visible.
                }
            }
        }
    }

    /** Hides [key] from the home shelf and returns its previous timestamp for undo. */
    fun hideFromShelf(key: String): Long? {
        val current = hiddenFromShelfPreference.get()
        val previous = current[key]
        val now = Clock.System.now().toEpochMilliseconds()
        hiddenFromShelfPreference.set(current + (key to now))
        syncCoordinator.markLocalDirty()
        return previous
    }

    fun restoreToShelf(key: String, previousHiddenAt: Long?) {
        val current = hiddenFromShelfPreference.get()
        val updated = if (previousHiddenAt == null) {
            current - key
        } else {
            current + (key to previousHiddenAt)
        }
        hiddenFromShelfPreference.set(updated)
        syncCoordinator.markLocalDirty()
    }

    suspend fun addToLibrary(mangaId: Long) {
        if (updateManga.awaitUpdateFavorite(mangaId, true)) {
            syncCoordinator.markLocalDirty()
        }
    }

    /** Saves a manga listed by a source and adds it to the library, returning its id. */
    suspend fun addSourceMangaToLibrary(sourceId: Long, manga: SManga): Long {
        val saved = networkToLocalManga(manga.toDomainManga(sourceId))
        if (!saved.favorite) {
            addToLibrary(saved.id)
        }
        return saved.id
    }

    /** Saves a manga listed by a source so it can be opened, returning its id. */
    suspend fun saveSourceManga(sourceId: Long, manga: SManga): Long {
        return networkToLocalManga(manga.toDomainManga(sourceId)).id
    }
}

/** Installed catalogues a reader can browse, preferred languages first. */
fun browsableSources(
    sources: List<Source>,
    languagePriority: List<String>,
    contentFilter: ContentFilterConfig,
): List<CatalogueSource> {
    return sources
        .filterIsInstance<CatalogueSource>()
        .filterNot { it.isLocal() || contentFilter.shouldHideExtension(false, it.name) }
        .sortedByLanguage(languagePriority) { it.lang }
}
