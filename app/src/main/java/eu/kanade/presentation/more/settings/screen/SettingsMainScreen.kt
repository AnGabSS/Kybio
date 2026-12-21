package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import androidx.navigation3.runtime.NavKey
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.PreferenceItem
import eu.kanade.presentation.more.settings.screen.about.getVersionName
import eu.kanade.presentation.more.settings.widget.AppThemeModePreferenceWidget
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.PrefsHorizontalPadding
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.AboutRoute
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.Navigator
import mihon.core.navigation.SettingsSearchRoute
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ChromeReaderMode
import mihon.icons.materialsymbols.rounded.Code
import mihon.icons.materialsymbols.rounded.CollectionsBookmark
import mihon.icons.materialsymbols.rounded.Download
import mihon.icons.materialsymbols.rounded.Explore
import mihon.icons.materialsymbols.rounded.Info
import mihon.icons.materialsymbols.rounded.Palette
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.rounded.Security
import mihon.icons.materialsymbols.rounded.Storage
import mihon.icons.materialsymbols.rounded.Sync
import mihon.presentation.core.util.isTabletUi
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Serializable
data object SettingsMainScreen : NavKey {

    @Composable
    private fun getPalerSurface(): Color {
        val surface = MaterialTheme.colorScheme.surface
        val dark = isSystemInDarkTheme()
        return remember(surface, dark) {
            val arr = FloatArray(3)
            ColorUtils.colorToHSL(surface.toArgb(), arr)
            arr[2] = if (dark) {
                arr[2] - 0.05f
            } else {
                arr[2] + 0.02f
            }.coerceIn(0f, 1f)
            Color.hsl(arr[0], arr[1], arr[2])
        }
    }

    @Composable
    fun Content() {
        val navigator = LocalNavigator.current
        val twoPane = isTabletUi()
        val containerColor = if (twoPane) getPalerSurface() else MaterialTheme.colorScheme.surface
        val topBarState = rememberTopAppBarState()

        Scaffold(
            topBarScrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(topBarState),
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.label_settings),
                    navigateUp = {
                        navigator.popTo { it == SettingsMainScreen }
                        navigator.pop()
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
            containerColor = containerColor,
            content = { contentPadding ->
                val state = rememberLazyListState()
                val detail = if (twoPane) {
                    navigator.routes.takeLastWhile { it != SettingsMainScreen }.firstOrNull()
                } else {
                    null
                }
                val selectedListIndex = detail
                    ?.let { listIndexOf(it) }
                    ?.takeIf { it > -1 } // Don't trigger if route for right side hasn't been added yet
                if (selectedListIndex != null) {
                    LaunchedEffect(Unit) {
                        state.animateScrollToItem(selectedListIndex)
                        if (selectedListIndex > 0) {
                            // Lift scroll
                            topBarState.contentOffset = topBarState.heightOffsetLimit
                        }
                    }
                }

                LazyColumn(
                    state = state,
                    contentPadding = contentPadding,
                ) {
                    item(key = "search") {
                        SearchField(onClick = { navigator.navigate(SettingsSearchRoute, twoPane) })
                    }
                    item(key = "shortcuts") {
                        Shortcuts()
                    }
                    groups.forEach { group ->
                        item(key = group.titleRes.resourceId) {
                            PreferenceGroupHeader(title = stringResource(group.titleRes))
                        }
                        group.items.forEach { item ->
                            item(key = item.titleRes.resourceId) {
                                CategoryRow(
                                    item = item,
                                    twoPane = twoPane,
                                    selected = item.screen == detail,
                                    onClick = { navigator.navigate(item.screen, twoPane) },
                                )
                            }
                        }
                    }
                }
            },
        )
    }

    @Composable
    private fun SearchField(onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(MR.strings.action_search_settings),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /** The settings people change most, editable here without opening their category. */
    @Composable
    private fun Shortcuts() {
        val graph = LocalContext.current.appGraph
        val uiPreferences = remember { graph.uiPreferences }
        val readerPreferences = remember { graph.readerPreferences }
        val downloadPreferences = remember { graph.downloadPreferences }
        val syncPreferences = remember { graph.syncPreferences }

        val themeModePref = uiPreferences.themeMode
        val themeMode by themeModePref.collectAsState()
        val syncEnabledPref = remember { syncPreferences.enabled() }
        val syncEnabled by syncEnabledPref.collectAsState()

        val shortcutItems = listOf(
            Preference.PreferenceItem.ListPreference(
                preference = readerPreferences.defaultReadingMode,
                entries = ReadingMode.entries.drop(1)
                    .associate { it.flagValue to stringResource(it.stringRes) },
                title = stringResource(MR.strings.pref_viewer_type),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = downloadPreferences.downloadOnlyOverWifi,
                title = stringResource(MR.strings.connected_to_wifi),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = syncPreferences.autoSyncEnabled(),
                title = stringResource(MR.strings.pref_cloud_sync_auto),
                visible = syncEnabled,
            ),
        )

        Column {
            PreferenceGroupHeader(title = stringResource(MR.strings.pref_category_shortcuts))
            Text(
                text = stringResource(MR.strings.pref_category_theme),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = PrefsHorizontalPadding, vertical = 8.dp),
            )
            AppThemeModePreferenceWidget(
                value = themeMode,
                onItemClick = {
                    themeModePref.set(it)
                    setAppCompatDelegateThemeMode(it)
                },
            )
            shortcutItems
                .filter { it.visible }
                .forEach { PreferenceItem(item = it, highlightKey = null) }
        }
    }

    @Composable
    private fun CategoryRow(
        item: Item,
        twoPane: Boolean,
        selected: Boolean,
        onClick: () -> Unit,
    ) {
        var modifier: Modifier = Modifier
        var contentColor = LocalContentColor.current
        if (twoPane) {
            modifier = Modifier
                .padding(horizontal = 8.dp)
                .clip(RoundedCornerShape(24.dp))
                .then(
                    if (selected) {
                        Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                    } else {
                        Modifier
                    },
                )
            if (selected) {
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            }
        }
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            TextPreferenceWidget(
                modifier = modifier,
                title = stringResource(item.titleRes),
                subtitle = item.formatSubtitle(),
                icon = item.icon,
                onPreferenceClick = onClick,
            )
        }
    }

    private fun Navigator.navigate(screen: NavKey, twoPane: Boolean) {
        if (twoPane) popTo { it == SettingsMainScreen }
        push(screen)
    }

    /** Position of [screen]'s row in the list: after the search field, the shortcuts and each group's header. */
    private fun listIndexOf(screen: NavKey): Int {
        var index = 2
        groups.forEach { group ->
            index++
            group.items.forEach { item ->
                if (item.screen == screen) return index
                index++
            }
        }
        return -1
    }

    private data class Group(
        val titleRes: StringResource,
        val items: List<Item>,
    )

    private data class Item(
        val titleRes: StringResource,
        val subtitleRes: StringResource? = null,
        val formatSubtitle: @Composable () -> String? = { subtitleRes?.let { stringResource(it) } },
        val icon: ImageVector,
        val screen: NavKey,
    )

    private val groups = listOf(
        Group(
            titleRes = MR.strings.pref_group_reading_appearance,
            items = listOf(
                Item(
                    titleRes = MR.strings.pref_category_appearance,
                    subtitleRes = MR.strings.pref_appearance_summary,
                    icon = MaterialSymbols.Rounded.Palette,
                    screen = SettingsAppearanceScreen,
                ),
                Item(
                    titleRes = MR.strings.pref_category_reader,
                    subtitleRes = MR.strings.pref_reader_summary,
                    icon = MaterialSymbols.AutoMirroredRounded.ChromeReaderMode,
                    screen = SettingsReaderScreen,
                ),
            ),
        ),
        Group(
            titleRes = MR.strings.pref_group_library_content,
            items = listOf(
                Item(
                    titleRes = MR.strings.pref_category_library,
                    subtitleRes = MR.strings.pref_library_summary,
                    icon = MaterialSymbols.Rounded.CollectionsBookmark,
                    screen = SettingsLibraryScreen,
                ),
                Item(
                    titleRes = MR.strings.pref_category_downloads,
                    subtitleRes = MR.strings.pref_downloads_summary,
                    icon = MaterialSymbols.Rounded.Download,
                    screen = SettingsDownloadScreen,
                ),
                Item(
                    titleRes = MR.strings.browse,
                    subtitleRes = MR.strings.pref_browse_summary,
                    icon = MaterialSymbols.Rounded.Explore,
                    screen = SettingsBrowseScreen,
                ),
                Item(
                    titleRes = MR.strings.pref_category_tracking,
                    subtitleRes = MR.strings.pref_tracking_summary,
                    icon = MaterialSymbols.Rounded.Sync,
                    screen = SettingsTrackingScreen,
                ),
            ),
        ),
        Group(
            titleRes = MR.strings.pref_group_account_privacy,
            items = listOf(
                Item(
                    titleRes = MR.strings.label_data_storage,
                    subtitleRes = MR.strings.pref_backup_summary,
                    icon = MaterialSymbols.Rounded.Storage,
                    screen = SettingsDataScreen,
                ),
                Item(
                    titleRes = MR.strings.pref_category_security,
                    subtitleRes = MR.strings.pref_security_summary,
                    icon = MaterialSymbols.Rounded.Security,
                    screen = SettingsSecurityScreen,
                ),
            ),
        ),
        Group(
            titleRes = MR.strings.pref_group_system,
            items = listOf(
                Item(
                    titleRes = MR.strings.pref_category_advanced,
                    subtitleRes = MR.strings.pref_advanced_summary,
                    icon = MaterialSymbols.Rounded.Code,
                    screen = SettingsAdvancedScreen,
                ),
                Item(
                    titleRes = MR.strings.pref_category_about,
                    formatSubtitle = {
                        "${stringResource(MR.strings.app_name)} ${getVersionName(buildTime = null)}"
                    },
                    icon = MaterialSymbols.Rounded.Info,
                    screen = AboutRoute,
                ),
            ),
        ),
    )
}

/**
 * Opens settings at [screen], or at the main screen if null. In two panes, reuses open settings as the list pane and
 * shows Appearance when no [screen] is given.
 */
fun Navigator.openSettings(screen: NavKey? = null, twoPane: Boolean) {
    if (!twoPane) {
        push(screen ?: SettingsMainScreen)
        return
    }
    if (!popTo { it == SettingsMainScreen }) push(SettingsMainScreen)
    push(screen ?: SettingsAppearanceScreen)
}
