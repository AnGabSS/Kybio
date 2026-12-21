package mihon.desktop.ui.home

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.desktop.DesktopAppContainer
import mihon.desktop.ui.components.CoverCard
import mihon.desktop.ui.components.CoverMenuAction
import mihon.desktop.ui.components.MangaBook3D
import mihon.desktop.ui.components.TintColors
import mihon.desktop.ui.components.rememberTintColors
import mihon.desktop.ui.components.tintedBackground
import mihon.desktop.ui.genre.FavoriteGenresDialog
import mihon.desktop.ui.genre.GenreChips
import mihon.desktop.ui.genre.browsableSources
import mihon.desktop.ui.manga.lastChapterPreference
import mihon.desktop.ui.util.saveNetworkManga
import mihon.domain.discover.ContentFilterConfig
import mihon.domain.discover.HomeItem
import mihon.domain.discover.HomeRecommendationsState
import mihon.domain.discover.RecommendationReason
import mihon.domain.discover.RecommendationSeeds
import mihon.domain.discover.RecommendationTarget
import mihon.domain.discover.favoriteGenresPreference
import mihon.domain.discover.hiddenFromShelfPreference
import mihon.domain.discover.hideHentaiPreference
import mihon.domain.discover.hideViolencePreference
import mihon.domain.discover.languagePriorityPreference
import mihon.domain.discover.mergeGenres
import mihon.domain.discover.mergeHomeItems
import mihon.domain.discover.resolveResumeChapter
import mihon.domain.discover.seedTitles
import mihon.domain.discover.shelfKey
import mihon.domain.discover.topGenres
import mihon.domain.discover.visibleRecommendations
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.MangaUpdate
import kotlin.time.Clock

private const val SHELF_LIMIT = 30
private const val RECENT_SEEDS = 2
private const val GENRE_ROWS = 4
private const val GENRE_CHIPS = 16
private const val PLACEHOLDER_COUNT = 6
private const val RECOMMENDATIONS_PER_PAGE = 6
private const val PAGE_SCROLL_FRACTION = 1f
private const val COVER_TEXT_SCALE = 1.25f
private val COVER_WIDTH = 198.dp
private val SHELF_ITEM_SPACING = 12.dp

@Composable
fun HomeScreen(
    container: DesktopAppContainer,
    selectedMangaId: Long?,
    onSelectManga: (Long) -> Unit,
    onOpenManga: (Long) -> Unit,
    onOpenChapter: (Long, Long) -> Unit,
    onBrowse: () -> Unit,
    onGlobalSearch: (String) -> Unit,
    onOpenGenre: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    onShowUndoMessage: (message: String, onUndo: () -> Unit) -> Unit,
    recommendations: HomeRecommendationsState,
    topBar: @Composable () -> Unit,
) {
    val historyFlow = remember(container) { container.getHistory.subscribe("") }
    val libraryFlow = remember(container) { container.getLibraryManga.subscribe() }
    val history by historyFlow.collectAsState(initial = null as List<HistoryWithRelations>?)
    val library by libraryFlow.collectAsState(initial = null as List<LibraryManga>?)

    val recommendationRows by recommendations.rows.collectAsState()

    val hiddenFromShelfPref = remember(container) { hiddenFromShelfPreference(container.preferenceStore) }
    val hiddenFromShelf by hiddenFromShelfPref.changes().collectAsState(initial = hiddenFromShelfPref.get())
    val libraryIds = remember(library) { library.orEmpty().mapTo(HashSet()) { it.id } }
    val libraryShelfKeys = remember(library) {
        library.orEmpty().associate { it.id to shelfKey(it.manga.source, it.manga.url) }
    }
    val missingHistoryIds = remember(history, libraryShelfKeys) {
        history.orEmpty()
            .map { it.mangaId }
            .filterNot { it in libraryShelfKeys }
            .toSet()
    }
    val historyShelfKeys by produceState(initialValue = emptyMap<Long, String>(), container, missingHistoryIds) {
        value = if (missingHistoryIds.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                buildMap {
                    for (mangaId in missingHistoryIds) {
                        try {
                            val manga = container.mangaRepository.getMangaById(mangaId)
                            put(mangaId, shelfKey(manga.source, manga.url))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Leave unresolved so a deleted or missing entry simply stays visible.
                        }
                    }
                }
            }
        }
    }
    val shelfKeysById = remember(libraryShelfKeys, historyShelfKeys) { libraryShelfKeys + historyShelfKeys }

    val shelf = mergeHomeItems(
        recentlyRead = history.orEmpty().map {
            HomeItem(
                mangaId = it.mangaId,
                title = it.title,
                coverUrl = it.coverData.url,
                shelfKey = shelfKeysById[it.mangaId],
                lastReadAtEpochMs = it.readAt?.toEpochMilliseconds(),
            )
        },
        library = library.orEmpty().map {
            HomeItem(
                mangaId = it.id,
                title = it.manga.title,
                coverUrl = it.manga.thumbnailUrl,
                shelfKey = shelfKeysById[it.id],
            )
        },
        limit = SHELF_LIMIT,
        hiddenFromShelf = hiddenFromShelf,
    )
    val selected = shelf.firstOrNull { it.mangaId == selectedMangaId } ?: shelf.firstOrNull()
    val colors = rememberTintColors(selected?.coverUrl)
    val libraryManga = library.orEmpty().map { it.manga }

    val allSources by container.sourceManager.sources.collectAsState(initial = emptyList())
    val priorityPref = remember(container) { languagePriorityPreference(container.preferenceStore) }
    val languagePriority by priorityPref.changes().collectAsState(initial = priorityPref.get())
    val hideHentaiPref = remember(container) { hideHentaiPreference(container.preferenceStore) }
    val hideViolencePref = remember(container) { hideViolencePreference(container.preferenceStore) }
    val hideHentai by hideHentaiPref.changes().collectAsState(initial = hideHentaiPref.get())
    val hideViolence by hideViolencePref.changes().collectAsState(initial = hideViolencePref.get())
    val contentFilter = ContentFilterConfig(hideHentai = hideHentai, hideViolence = hideViolence)
    val favoritesPref = remember(container) { favoriteGenresPreference(container.preferenceStore) }
    val favoriteGenres by favoritesPref.changes().collectAsState(initial = favoritesPref.get())
    val libraryGenres = topGenres(libraryManga, GENRE_CHIPS)
    var isEditingFavorites by remember { mutableStateOf(false) }

    val currentHistory = history
    if (currentHistory != null && library != null) {
        val seeds = RecommendationSeeds(
            recentTitles = seedTitles(currentHistory.map { it.title }, RECENT_SEEDS),
            genres = mergeGenres(favoriteGenres, libraryGenres, GENRE_ROWS),
            sources = browsableSources(allSources, languagePriority, contentFilter),
            contentFilter = contentFilter,
        )
        LaunchedEffect(seeds) { recommendations.load(seeds) }
    }

    val scope = rememberCoroutineScope()
    fun restoreToShelf(key: String, previousHiddenAt: Long?) {
        val current = hiddenFromShelfPref.get()
        val updated = if (previousHiddenAt == null) {
            current - key
        } else {
            current + (key to previousHiddenAt)
        }
        hiddenFromShelfPref.set(updated)
        container.syncCoordinator.markLocalDirty()
    }
    fun removeFromShelf(item: HomeItem) {
        val key = item.shelfKey ?: return
        val current = hiddenFromShelfPref.get()
        val previous = current[key]
        val now = Clock.System.now().toEpochMilliseconds()
        hiddenFromShelfPref.set(current + (key to now))
        container.syncCoordinator.markLocalDirty()
        onShowUndoMessage("Removido da estante") {
            restoreToShelf(key, previous)
        }
    }
    fun addShelfItemToLibrary(mangaId: Long) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    container.mangaRepository.update(
                        MangaUpdate(mangaId) { favoriteAt = Clock.System.now() },
                    )
                }
                container.syncCoordinator.markLocalDirty()
                onShowMessage("Adicionado à biblioteca")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onShowMessage("Erro ao adicionar mangá: ${e.message ?: e::class.simpleName}")
            }
        }
    }
    fun addRecommendationToLibrary(target: RecommendationTarget.Source) {
        scope.launch {
            try {
                val saved = saveNetworkManga(container, target.sourceId, target.manga)
                if (!saved.favorite) {
                    withContext(Dispatchers.IO) {
                        container.mangaRepository.update(
                            MangaUpdate(saved.id) { favoriteAt = Clock.System.now() },
                        )
                    }
                    container.syncCoordinator.markLocalDirty()
                }
                onShowMessage("Adicionado à biblioteca")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onShowMessage("Erro ao adicionar mangá: ${e.message ?: e::class.simpleName}")
            }
        }
    }
    fun openRecommendation(target: RecommendationTarget) {
        when (target) {
            is RecommendationTarget.Search -> onGlobalSearch(target.query)
            is RecommendationTarget.Source -> scope.launch {
                try {
                    onOpenManga(saveNetworkManga(container, target.sourceId, target.manga).id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onShowMessage("Erro ao abrir mangá: ${e.message ?: e::class.simpleName}")
                }
            }
        }
    }

    if (isEditingFavorites) {
        FavoriteGenresDialog(
            favorites = favoriteGenres,
            suggestions = libraryGenres,
            onChange = favoritesPref::set,
            onDismiss = { isEditingFavorites = false },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .tintedBackground(colors.tint),
    ) {
        topBar()

        val isLoaded = history != null && library != null
        if (selected == null) {
            if (isLoaded) EmptyHome(onBrowse)
            return@Column
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 40.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            HomeHero(
                container = container,
                item = selected,
                lastReadChapterId = history.orEmpty().firstOrNull { it.mangaId == selected.mangaId }?.chapterId,
                colors = colors,
                onOpenManga = { onOpenManga(selected.mangaId) },
                onOpenChapter = { chapterId -> onOpenChapter(selected.mangaId, chapterId) },
            )

            CoverShelf(title = "Na sua estante") { cardWidth ->
                items(shelf, key = { it.mangaId }) { item ->
                    val isSelected = item.mangaId == selected.mangaId
                    val isInLibrary = item.mangaId in libraryIds
                    val menuActions = buildList {
                        add(
                            CoverMenuAction(
                                label = "Ir para detalhes",
                                icon = Icons.Default.Info,
                                onClick = { onOpenManga(item.mangaId) },
                            ),
                        )
                        if (!isInLibrary) {
                            add(
                                CoverMenuAction(
                                    label = "Adicionar à biblioteca",
                                    icon = Icons.Default.Favorite,
                                    onClick = { addShelfItemToLibrary(item.mangaId) },
                                ),
                            )
                        }
                        if (item.shelfKey != null) {
                            add(
                                CoverMenuAction(
                                    label = "Remover da estante",
                                    icon = Icons.Default.Remove,
                                    destructive = true,
                                    onClick = { removeFromShelf(item) },
                                ),
                            )
                        }
                    }
                    CoverCard(
                        title = item.title,
                        coverUrl = item.coverUrl,
                        highlight = colors.accent.takeIf { isSelected },
                        // A second click on the highlighted cover opens it.
                        onClick = {
                            if (isSelected) onOpenManga(item.mangaId) else onSelectManga(item.mangaId)
                        },
                        titleScale = COVER_TEXT_SCALE,
                        contextMenuActions = menuActions,
                        modifier = Modifier.width(cardWidth),
                    )
                }
            }

            val chipGenres = mergeGenres(favoriteGenres, libraryGenres, GENRE_CHIPS)
            Text(text = "Explorar por gênero", style = MaterialTheme.typography.titleLarge)
            GenreChips(
                genres = chipGenres,
                favorites = favoriteGenres,
                onOpenGenre = onOpenGenre,
                onEditFavorites = { isEditingFavorites = true },
            )

            recommendationRows.forEach { row ->
                val visibleItems = row.items?.let { visibleRecommendations(it, libraryManga, contentFilter) }
                if (visibleItems?.isEmpty() == true) return@forEach

                CoverShelf(
                    title = row.reason.title(),
                    visibleItemsPerPage = RECOMMENDATIONS_PER_PAGE,
                ) { cardWidth ->
                    if (visibleItems == null) {
                        items(PLACEHOLDER_COUNT) { CoverPlaceholder(width = cardWidth) }
                    } else {
                        items(visibleItems, key = { it.title }) { item ->
                            val menuActions = when (val target = item.target) {
                                is RecommendationTarget.Source -> listOf(
                                    CoverMenuAction(
                                        label = "Ir para detalhes",
                                        icon = Icons.Default.Info,
                                        onClick = { openRecommendation(target) },
                                    ),
                                    CoverMenuAction(
                                        label = "Adicionar à biblioteca",
                                        icon = Icons.Default.Favorite,
                                        onClick = { addRecommendationToLibrary(target) },
                                    ),
                                )

                                is RecommendationTarget.Search -> listOf(
                                    CoverMenuAction(
                                        label = "Buscar nas fontes",
                                        icon = Icons.Default.Search,
                                        onClick = { openRecommendation(target) },
                                    ),
                                )
                            }
                            CoverCard(
                                title = item.title,
                                coverUrl = item.coverUrl,
                                onClick = { openRecommendation(item.target) },
                                titleScale = COVER_TEXT_SCALE,
                                titleAlign = TextAlign.Center,
                                contextMenuActions = menuActions,
                                modifier = Modifier.width(cardWidth),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverShelf(
    title: String,
    visibleItemsPerPage: Int? = null,
    content: LazyListScope.(cardWidth: Dp) -> Unit,
) {
    Text(text = title, style = MaterialTheme.typography.titleLarge)
    val rowState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val flingBehavior = ScrollableDefaults.flingBehavior()
    fun scrollByPage(direction: Int) {
        val viewportWidth = rowState.layoutInfo.viewportSize.width
        scope.launch { rowState.animateScrollBy(direction * viewportWidth * PAGE_SCROLL_FRACTION) }
    }

    Column(modifier = Modifier.padding(bottom = 16.dp)) {
        BoxWithConstraints {
            val cardWidth = if (visibleItemsPerPage != null && visibleItemsPerPage > 0) {
                val totalSpacing = SHELF_ITEM_SPACING * (visibleItemsPerPage - 1)
                ((maxWidth - totalSpacing) / visibleItemsPerPage).coerceAtLeast(160.dp)
            } else {
                COVER_WIDTH
            }
            LazyRow(
                state = rowState,
                horizontalArrangement = Arrangement.spacedBy(SHELF_ITEM_SPACING),
                contentPadding = PaddingValues(bottom = 8.dp),
                // Desktop LazyRow only scrolls with the wheel; this adds click-and-drag with the mouse.
                modifier = Modifier.draggable(
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { delta -> rowState.dispatchRawDelta(-delta) },
                    onDragStopped = { velocity ->
                        rowState.scroll { with(flingBehavior) { performFling(-velocity) } }
                    },
                ),
                content = { content(cardWidth) },
            )
            if (rowState.canScrollBackward) {
                ShelfArrow(
                    icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = "Anterior",
                    onClick = { scrollByPage(-1) },
                    modifier = Modifier.align(Alignment.CenterStart),
                )
            }
            if (rowState.canScrollForward) {
                ShelfArrow(
                    icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Próximo",
                    onClick = { scrollByPage(1) },
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        }
        HorizontalScrollbar(
            adapter = rememberScrollbarAdapter(rowState),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ShelfArrow(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalIconButton(
        onClick = onClick,
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f),
        ),
        modifier = modifier
            .padding(horizontal = 8.dp)
            .size(44.dp)
            .shadow(8.dp, CircleShape),
    ) {
        Icon(imageVector = icon, contentDescription = contentDescription)
    }
}

@Composable
private fun CoverPlaceholder(width: Dp = COVER_WIDTH) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier
            .padding(4.dp)
            .width(width)
            .aspectRatio(2f / 3f),
    ) {}
}

@Composable
private fun HomeHero(
    container: DesktopAppContainer,
    item: HomeItem,
    lastReadChapterId: Long?,
    colors: TintColors,
    onOpenManga: () -> Unit,
    onOpenChapter: (Long) -> Unit,
) {
    val chapters by produceState(initialValue = emptyList<Chapter>(), item.mangaId) {
        value = emptyList()
        container.chapterRepository.getChapterByMangaIdAsFlow(item.mangaId).collect { value = it }
    }
    val lastOpenedId = lastReadChapterId
        ?: lastChapterPreference(container.preferenceStore, item.mangaId).get()
    val resumeChapter = resolveResumeChapter(chapters, lastOpenedId)
    val readCount = chapters.count { it.read }
    val unreadCount = chapters.size - readCount
    val hasStarted = lastReadChapterId != null || readCount > 0

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 340.dp),
        horizontalArrangement = Arrangement.spacedBy(40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = if (hasStarted) "Continue de onde parou" else "Comece a ler",
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = item.title,
                style = MaterialTheme.typography.displayMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 680.dp),
            )

            if (resumeChapter != null) {
                val details = listOfNotNull(
                    resumeChapter.name,
                    "página ${resumeChapter.lastPageRead + 1}".takeIf {
                        !resumeChapter.read && resumeChapter.lastPageRead > 0
                    },
                    when (unreadCount) {
                        0 -> "tudo lido"
                        1 -> "1 capítulo não lido"
                        else -> "$unreadCount capítulos não lidos"
                    },
                )
                Text(text = details.joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
                LinearProgressIndicator(
                    progress = { readCount.toFloat() / chapters.size },
                    color = colors.accent,
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f),
                    drawStopIndicator = {},
                    modifier = Modifier
                        .width(320.dp)
                        .height(6.dp),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (resumeChapter != null) {
                    Button(
                        onClick = { onOpenChapter(resumeChapter.id) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent,
                        ),
                        modifier = Modifier.height(48.dp),
                    ) {
                        Text(if (hasStarted) "Continuar lendo" else "Começar a ler")
                    }
                }
                OutlinedButton(
                    onClick = onOpenManga,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                    modifier = Modifier.height(48.dp),
                ) {
                    Text("Ver detalhes")
                }
            }
        }

        MangaBook3D(
            title = item.title,
            coverUrl = item.coverUrl,
            tintColors = colors,
            modifier = Modifier
                .padding(end = 24.dp)
                .size(width = 250.dp, height = 350.dp),
        )
    }
}

@Composable
private fun EmptyHome(onBrowse: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "Sua estante está vazia", style = MaterialTheme.typography.headlineSmall)
            Text(
                text = "Explore as fontes ou restaure um backup .tachibk em Ajustes.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onBrowse) {
                Text("Explorar fontes")
            }
        }
    }
}

private fun RecommendationReason.title(): String {
    return when (this) {
        RecommendationReason.Trending -> "Em alta agora"
        is RecommendationReason.BecauseYouRead -> "Porque você leu $title"
        is RecommendationReason.MoreOfGenre -> "Mais de $genre"
        is RecommendationReason.PopularIn -> "Popular em $sourceName"
    }
}
