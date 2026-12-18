package eu.kanade.presentation.more.settings.screen

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MultiChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.data.CloudVersionHistoryDialog
import eu.kanade.presentation.more.settings.screen.data.DisconnectCloudSyncDialog
import eu.kanade.presentation.more.settings.screen.data.FirstSyncChoiceDialog
import eu.kanade.presentation.more.settings.screen.data.ForcePullCloudSyncDialog
import eu.kanade.presentation.more.settings.screen.data.ForcePushCloudSyncDialog
import eu.kanade.presentation.more.settings.screen.data.StorageInfo
import eu.kanade.presentation.more.settings.screen.data.disconnectCloudSync
import eu.kanade.presentation.more.settings.screen.data.formatSyncTimestamp
import eu.kanade.presentation.more.settings.screen.data.syncErrorMessage
import eu.kanade.presentation.more.settings.widget.BasePreferenceWidget
import eu.kanade.presentation.more.settings.widget.PrefsHorizontalPadding
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.data.backup.create.BackupCreateWorker
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreWorker
import eu.kanade.tachiyomi.data.export.LibraryExporter
import eu.kanade.tachiyomi.data.export.LibraryExporter.ExportOptions
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.launchOrToast
import eu.kanade.tachiyomi.util.system.startActivityOrToast
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.navigation.CreateBackupRoute
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.RestoreBackupRoute
import mihon.core.sync.SyncError
import mihon.core.sync.SyncTrigger
import mihon.core.sync.SyncUiState
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Help
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.TextButton
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Serializable
data object SettingsDataScreen : SearchableSettings {

    private val cloudSyncActionBusy = MutableStateFlow(false)

    val restorePreferenceKeyString = MR.strings.label_backup

    const val HELP_URL = "https://github.com/AnGabSS/Kybio"

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.label_data_storage

    @Composable
    override fun RowScope.AppBarAction() {
        val uriHandler = LocalUriHandler.current
        IconButton(onClick = { uriHandler.openUri(HELP_URL) }) {
            Icon(
                imageVector = MaterialSymbols.AutoMirroredRounded.Help,
                contentDescription = stringResource(MR.strings.tracking_guide),
            )
        }
    }

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val backupPreferences = remember { context.appGraph.backupPreferences }
        val storagePreferences = remember { context.appGraph.storagePreferences }

        return listOf(
            getStorageLocationPref(storagePreferences = storagePreferences),
            Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.pref_storage_location_info)),

            getCloudSyncGroup(),
            getBackupAndRestoreGroup(backupPreferences = backupPreferences),
            getDataGroup(),
            getExportGroup(),
        )
    }

    @Composable
    fun storageLocationPicker(
        storageDirPref: tachiyomi.core.common.preference.Preference<String>,
    ): ManagedActivityResultLauncher<Uri?, Uri?> {
        val context = LocalContext.current

        return rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION

                // For some reason InkBook devices do not implement the SAF properly. Persistable URI grants do not
                // work. However, simply retrieving the URI and using it works fine for these devices. Access is not
                // revoked after the app is closed or the device is restarted.
                // This also holds for some Samsung devices. Thus, we simply execute inside of a try-catch block and
                // ignore the exception if it is thrown.
                try {
                    context.contentResolver.takePersistableUriPermission(uri, flags)
                } catch (e: SecurityException) {
                    logcat(LogPriority.ERROR, e)
                    context.toast(MR.strings.file_picker_uri_permission_unsupported)
                }

                UniFile.fromUri(context, uri)?.let {
                    storageDirPref.set(it.uri.toString())
                }
            }
        }
    }

    @Composable
    fun storageLocationText(
        storageDirPref: tachiyomi.core.common.preference.Preference<String>,
    ): String {
        val context = LocalContext.current
        val storageDir by storageDirPref.collectAsState()

        if (storageDir == storageDirPref.defaultValue()) {
            return stringResource(MR.strings.no_location_set)
        }

        return remember(storageDir) {
            val file = UniFile.fromUri(context, storageDir.toUri())
            file?.displayablePath
        } ?: stringResource(MR.strings.invalid_location, storageDir)
    }

    @Composable
    private fun getStorageLocationPref(
        storagePreferences: StoragePreferences,
    ): Preference.PreferenceItem.TextPreference {
        val context = LocalContext.current
        val pickStorageLocation = storageLocationPicker(storagePreferences.baseStorageDirectory)

        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_storage_location),
            subtitle = storageLocationText(storagePreferences.baseStorageDirectory),
            onClick = { pickStorageLocation.launchOrToast(context, null) },
        )
    }

    @Composable
    private fun getCloudSyncGroup(): Preference.PreferenceGroup {
        val context = LocalContext.current
        val appContext = remember(context) { context.applicationContext }
        val graph = remember(context) { context.appGraph }
        val appScope = remember(graph) { graph.appCoroutineScope }
        val syncPreferences = remember(graph) { graph.syncPreferences }
        val syncCoordinator = remember(graph) { graph.syncCoordinator }
        val googleOAuthClient = remember(graph) { graph.googleOAuthClient }
        val authProvider = remember(graph) { graph.androidGoogleAuthProvider }
        val isCloudSyncConfigured = remember(graph) { graph.isCloudSyncConfigured }

        val syncState by syncCoordinator.state.collectAsState()
        val isActionBusy by cloudSyncActionBusy.collectAsState()
        val connectedEmail by remember(syncPreferences) { syncPreferences.connectedEmail() }.collectAsState()
        val lastSyncAtEpochMs by remember(syncPreferences) { syncPreferences.lastSyncAt() }.collectAsState()

        var showVersionHistoryDialog by remember { mutableStateOf(false) }
        var showDisconnectDialog by remember { mutableStateOf(false) }
        var showForcePushDialog by remember { mutableStateOf(false) }
        var showForcePullDialog by remember { mutableStateOf(false) }
        var showManualFirstSyncDialog by remember { mutableStateOf(false) }

        val isSyncBusy = isActionBusy || syncState is SyncUiState.Syncing

        fun launchSyncAction(
            onRejected: (() -> Unit)? = null,
            block: suspend () -> String?,
        ) {
            if (syncCoordinator.state.value is SyncUiState.Syncing || !cloudSyncActionBusy.compareAndSet(false, true)) {
                onRejected?.invoke()
                return
            }
            // Launch on app scope so leaving Settings never cancels sync, restore, or disconnect mid-flight.
            appScope.launch {
                try {
                    val message = block()
                    if (message != null) {
                        withContext(Dispatchers.Main) {
                            appContext.toast(message)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Cloud sync action failed" }
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty()
                    withContext(Dispatchers.Main) {
                        appContext.toast(appContext.stringResource(MR.strings.sync_failed, detail))
                    }
                } finally {
                    cloudSyncActionBusy.value = false
                }
            }
        }

        fun startGoogleSignIn() {
            if (!isCloudSyncConfigured || isSyncBusy) return
            launchSyncAction {
                val intent = withContext(Dispatchers.IO) {
                    authProvider.buildSignInIntent(appContext)
                }
                withContext(Dispatchers.Main) {
                    appContext.startActivityOrToast(intent)
                }
                null
            }
        }

        val pendingFirstSync = syncState as? SyncUiState.NeedsFirstSyncChoice
        if (showManualFirstSyncDialog && pendingFirstSync != null) {
            FirstSyncChoiceDialog(
                local = pendingFirstSync.local,
                remote = pendingFirstSync.remote,
                onChoose = { resolution ->
                    showManualFirstSyncDialog = false
                    launchSyncAction {
                        syncCoordinator.resolveFirstSync(resolution).fold(
                            onSuccess = { appContext.stringResource(MR.strings.sync_first_sync_completed) },
                            onFailure = { error ->
                                val detail = error.message?.takeIf { it.isNotBlank() }
                                    ?: error::class.simpleName.orEmpty()
                                appContext.stringResource(MR.strings.sync_failed, detail)
                            },
                        )
                    }
                },
                onDismiss = { showManualFirstSyncDialog = false },
            )
        }

        if (showVersionHistoryDialog) {
            CloudVersionHistoryDialog(
                listVersions = { syncCoordinator.listCloudVersions() },
                isRestoring = isSyncBusy,
                onDismiss = { showVersionHistoryDialog = false },
                onRestoreVersion = { versionId, onFinished ->
                    launchSyncAction(
                        onRejected = { onFinished(false) },
                    ) {
                        try {
                            syncCoordinator.restoreCloudVersion(versionId).fold(
                                onSuccess = {
                                    withContext(Dispatchers.Main) { onFinished(true) }
                                    appContext.stringResource(MR.strings.sync_history_restored)
                                },
                                onFailure = { error ->
                                    withContext(Dispatchers.Main) { onFinished(false) }
                                    val detail = error.message?.takeIf { it.isNotBlank() }
                                        ?: error::class.simpleName.orEmpty()
                                    appContext.stringResource(MR.strings.sync_history_restore_failed, detail)
                                },
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { onFinished(false) }
                            val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty()
                            appContext.stringResource(MR.strings.sync_history_restore_failed, detail)
                        }
                    }
                },
            )
        }

        if (showDisconnectDialog) {
            DisconnectCloudSyncDialog(
                onConfirm = {
                    showDisconnectDialog = false
                    launchSyncAction {
                        disconnectCloudSync(
                            disconnectOAuth = { googleOAuthClient.disconnect() },
                            onCoordinatorDisconnected = { syncCoordinator.onDisconnected() },
                        )
                        appContext.stringResource(MR.strings.sync_disconnected)
                    }
                },
                onDismiss = { showDisconnectDialog = false },
            )
        }

        if (showForcePushDialog) {
            ForcePushCloudSyncDialog(
                onConfirm = {
                    showForcePushDialog = false
                    launchSyncAction {
                        syncCoordinator.forcePush().fold(
                            onSuccess = { appContext.stringResource(MR.strings.sync_force_push_completed) },
                            onFailure = { error ->
                                val detail = error.message?.takeIf { it.isNotBlank() }
                                    ?: error::class.simpleName.orEmpty()
                                appContext.stringResource(MR.strings.sync_force_push_failed, detail)
                            },
                        )
                    }
                },
                onDismiss = { showForcePushDialog = false },
            )
        }

        if (showForcePullDialog) {
            ForcePullCloudSyncDialog(
                onConfirm = {
                    showForcePullDialog = false
                    launchSyncAction {
                        syncCoordinator.forcePull().fold(
                            onSuccess = { appContext.stringResource(MR.strings.sync_force_pull_completed) },
                            onFailure = { error ->
                                val detail = error.message?.takeIf { it.isNotBlank() }
                                    ?: error::class.simpleName.orEmpty()
                                appContext.stringResource(MR.strings.sync_force_pull_failed, detail)
                            },
                        )
                    }
                },
                onDismiss = { showForcePullDialog = false },
            )
        }

        val items = if (syncState is SyncUiState.Disconnected) {
            listOf(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_cloud_sync_connect),
                    subtitle = if (isCloudSyncConfigured) {
                        stringResource(MR.strings.pref_cloud_sync_description)
                    } else {
                        stringResource(MR.strings.pref_cloud_sync_not_configured)
                    },
                    onClick = if (isCloudSyncConfigured && !isSyncBusy) {
                        { startGoogleSignIn() }
                    } else {
                        null
                    },
                ),
            )
        } else {
            val accountTitle = connectedEmail.ifBlank {
                stringResource(MR.strings.pref_cloud_sync_connected_account)
            }
            listOf(
                Preference.PreferenceItem.CustomPreference(
                    title = accountTitle,
                ) {
                    BasePreferenceWidget(
                        subcomponent = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PrefsHorizontalPadding, vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = accountTitle,
                                    style = MaterialTheme.typography.bodyLarge,
                                )

                                when (val state = syncState) {
                                    SyncUiState.Syncing -> {
                                        Text(
                                            text = stringResource(MR.strings.sync_status_syncing),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }

                                    is SyncUiState.Idle -> {
                                        val effectiveLastSync = state.lastSyncAtEpochMs.takeIf { it > 0L }
                                            ?: lastSyncAtEpochMs
                                        val baseStatus = if (effectiveLastSync > 0L) {
                                            stringResource(
                                                MR.strings.sync_status_last_sync,
                                                formatSyncTimestamp(effectiveLastSync),
                                            )
                                        } else {
                                            stringResource(MR.strings.sync_status_never_synced)
                                        }
                                        val statusText = if (state.hasPendingChanges) {
                                            "$baseStatus · ${stringResource(MR.strings.sync_status_pending_changes)}"
                                        } else {
                                            baseStatus
                                        }
                                        Text(
                                            text = statusText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }

                                    is SyncUiState.NeedsFirstSyncChoice -> {
                                        Surface(
                                            color = MaterialTheme.colorScheme.errorContainer,
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                            shape = RoundedCornerShape(8.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(MR.strings.sync_first_sync_banner),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                Button(
                                                    enabled = !isSyncBusy,
                                                    onClick = { showManualFirstSyncDialog = true },
                                                ) {
                                                    Text(stringResource(MR.strings.sync_first_sync_choose_action))
                                                }
                                            }
                                        }
                                    }

                                    is SyncUiState.Error -> {
                                        Surface(
                                            color = MaterialTheme.colorScheme.errorContainer,
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                            shape = RoundedCornerShape(8.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    text = syncErrorMessage(state.error, state.message),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                if (state.hasPendingChanges) {
                                                    Text(
                                                        text = stringResource(
                                                            MR.strings.sync_status_local_pending_notice,
                                                        ),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                                if (state.error == SyncError.AUTH_EXPIRED && isCloudSyncConfigured) {
                                                    Button(
                                                        enabled = !isSyncBusy,
                                                        onClick = { startGoogleSignIn() },
                                                    ) {
                                                        Text(stringResource(MR.strings.pref_cloud_sync_reconnect))
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    SyncUiState.Disconnected -> Unit
                                }
                            }
                        },
                    )
                },
                Preference.PreferenceItem.SwitchPreference(
                    preference = syncPreferences.autoSyncEnabled(),
                    title = stringResource(MR.strings.pref_cloud_sync_auto),
                    subtitle = stringResource(MR.strings.pref_cloud_sync_auto_summary),
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_cloud_sync_now),
                    onClick = if (!isSyncBusy) {
                        {
                            launchSyncAction {
                                syncCoordinator.syncNow(SyncTrigger.MANUAL).fold(
                                    onSuccess = {
                                        if (syncCoordinator.state.value is SyncUiState.Idle) {
                                            appContext.stringResource(MR.strings.sync_completed)
                                        } else {
                                            null
                                        }
                                    },
                                    onFailure = { error ->
                                        val detail = error.message?.takeIf { it.isNotBlank() }
                                            ?: error::class.simpleName.orEmpty()
                                        appContext.stringResource(MR.strings.sync_failed, detail)
                                    },
                                )
                            }
                        }
                    } else {
                        null
                    },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_cloud_sync_restore_version),
                    onClick = if (!isSyncBusy) {
                        { showVersionHistoryDialog = true }
                    } else {
                        null
                    },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_cloud_sync_force_push),
                    subtitle = stringResource(MR.strings.pref_cloud_sync_force_push_summary),
                    onClick = if (!isSyncBusy) {
                        { showForcePushDialog = true }
                    } else {
                        null
                    },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_cloud_sync_force_pull),
                    subtitle = stringResource(MR.strings.pref_cloud_sync_force_pull_summary),
                    onClick = if (!isSyncBusy) {
                        { showForcePullDialog = true }
                    } else {
                        null
                    },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_cloud_sync_disconnect),
                    onClick = if (!isSyncBusy) {
                        { showDisconnectDialog = true }
                    } else {
                        null
                    },
                ),
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_cloud_sync),
            preferenceItems = items,
        )
    }

    @Composable
    private fun getBackupAndRestoreGroup(backupPreferences: BackupPreferences): Preference.PreferenceGroup {
        val context = LocalContext.current
        val navigator = LocalNavigator.current
        val scope = rememberCoroutineScope()

        val lastAutoBackup by backupPreferences.lastAutoBackupTimestamp.collectAsState()

        val chooseBackup = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) {
            if (it == null) {
                context.toast(MR.strings.file_null_uri_error)
                return@rememberLauncherForActivityResult
            }

            try {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                logcat(LogPriority.ERROR, e)
            }

            navigator.push(RestoreBackupRoute(it.toString()))
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.label_backup),
            preferenceItems = listOf(
                // Manual actions
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(restorePreferenceKeyString),
                ) {
                    BasePreferenceWidget(
                        subcomponent = {
                            MultiChoiceSegmentedButtonRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(intrinsicSize = IntrinsicSize.Min)
                                    .padding(horizontal = PrefsHorizontalPadding),
                            ) {
                                SegmentedButton(
                                    modifier = Modifier.fillMaxHeight(),
                                    checked = false,
                                    onCheckedChange = { navigator.push(CreateBackupRoute) },
                                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                                ) {
                                    Text(stringResource(MR.strings.pref_create_backup))
                                }
                                SegmentedButton(
                                    modifier = Modifier.fillMaxHeight(),
                                    checked = false,
                                    onCheckedChange = {
                                        scope.launch {
                                            if (!BackupRestoreWorker.isRunning(context.workManager)) {
                                                if (DeviceUtil.isMiui && DeviceUtil.isMiuiOptimizationDisabled()) {
                                                    context.toast(MR.strings.restore_miui_warning)
                                                }
                                                chooseBackup.launchOrToast(context, arrayOf("*/*"))
                                            } else {
                                                context.toast(MR.strings.restore_in_progress)
                                            }
                                        }
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                                ) {
                                    Text(stringResource(MR.strings.pref_restore_backup))
                                }
                            }
                        },
                    )
                },

                // Automatic backups
                Preference.PreferenceItem.ListPreference(
                    preference = backupPreferences.backupInterval,
                    entries = mapOf(
                        0 to stringResource(MR.strings.off),
                        6 to stringResource(MR.strings.update_6hour),
                        12 to stringResource(MR.strings.update_12hour),
                        24 to stringResource(MR.strings.update_24hour),
                        48 to stringResource(MR.strings.update_48hour),
                        168 to stringResource(MR.strings.update_weekly),
                    ),
                    title = stringResource(MR.strings.pref_backup_interval),
                    onValueChanged = {
                        BackupCreateWorker.setupTask(context, it)
                        true
                    },
                ),
                Preference.PreferenceItem.InfoPreference(
                    stringResource(MR.strings.backup_info) + "\n\n" +
                        stringResource(MR.strings.last_auto_backup_info, relativeTimeSpanString(lastAutoBackup)),
                ),
            ),
        )
    }

    @Composable
    private fun getDataGroup(): Preference.PreferenceGroup {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val libraryPreferences = remember { context.appGraph.libraryPreferences }

        val chapterCache = remember { context.appGraph.chapterCache }
        var cacheReadableSizeSema by remember { mutableIntStateOf(0) }
        val cacheReadableSize by produceState("", cacheReadableSizeSema) {
            value = chapterCache.readableSize()
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_storage_usage),
            preferenceItems = listOf(
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(MR.strings.pref_storage_usage),
                ) {
                    BasePreferenceWidget(
                        subcomponent = {
                            StorageInfo(
                                modifier = Modifier.padding(horizontal = PrefsHorizontalPadding),
                            )
                        },
                    )
                },

                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_clear_chapter_cache),
                    subtitle = stringResource(MR.strings.used_cache, cacheReadableSize),
                    onClick = {
                        scope.launch {
                            try {
                                val deletedFiles = chapterCache.clear()
                                context.toast(context.stringResource(MR.strings.cache_deleted, deletedFiles))
                                cacheReadableSizeSema++
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                logcat(LogPriority.ERROR, e)
                                context.toast(MR.strings.cache_delete_error)
                            }
                        }
                    },
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = libraryPreferences.autoClearChapterCache,
                    title = stringResource(MR.strings.pref_auto_clear_chapter_cache),
                ),
            ),
        )
    }

    @Composable
    private fun getExportGroup(): Preference.PreferenceGroup {
        var showDialog by remember { mutableStateOf(false) }
        var exportOptions by remember {
            mutableStateOf(
                ExportOptions(
                    includeTitle = true,
                    includeAuthor = true,
                    includeArtist = true,
                ),
            )
        }

        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val getFavorites = remember { context.appGraph.getFavorites }
        var favorites by remember { mutableStateOf<List<Manga>>(emptyList()) }
        LaunchedEffect(Unit) {
            favorites = getFavorites.await()
        }

        val saveFileLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("text/csv"),
        ) { uri ->
            uri?.let {
                scope.launch {
                    LibraryExporter.exportToCsv(
                        context = context,
                        uri = it,
                        favorites = favorites,
                        options = exportOptions,
                        onExportComplete = {
                            scope.launch(Dispatchers.Main) {
                                context.toast(MR.strings.library_exported)
                            }
                        },
                    )
                }
            }
        }

        if (showDialog) {
            ColumnSelectionDialog(
                options = exportOptions,
                onConfirm = { options ->
                    exportOptions = options
                    saveFileLauncher.launchOrToast(context, "kybio_library.csv")
                },
                onDismissRequest = { showDialog = false },
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.export),
            preferenceItems = listOf(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.library_list),
                    onClick = { showDialog = true },
                ),
            ),
        )
    }

    @Composable
    private fun ColumnSelectionDialog(
        options: ExportOptions,
        onConfirm: (ExportOptions) -> Unit,
        onDismissRequest: () -> Unit,
    ) {
        var titleSelected by remember { mutableStateOf(options.includeTitle) }
        var authorSelected by remember { mutableStateOf(options.includeAuthor) }
        var artistSelected by remember { mutableStateOf(options.includeArtist) }

        AlertDialog(
            onDismissRequest = onDismissRequest,
            title = {
                Text(text = stringResource(MR.strings.migration_dialog_what_to_include))
            },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = titleSelected,
                            onCheckedChange = { checked ->
                                titleSelected = checked
                                if (!checked) {
                                    authorSelected = false
                                    artistSelected = false
                                }
                            },
                        )
                        Text(text = stringResource(MR.strings.title))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = authorSelected,
                            onCheckedChange = { authorSelected = it },
                            enabled = titleSelected,
                        )
                        Text(text = stringResource(MR.strings.author))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = artistSelected,
                            onCheckedChange = { artistSelected = it },
                            enabled = titleSelected,
                        )
                        Text(text = stringResource(MR.strings.artist))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onConfirm(
                            ExportOptions(
                                includeTitle = titleSelected,
                                includeAuthor = authorSelected,
                                includeArtist = artistSelected,
                            ),
                        )
                        onDismissRequest()
                    },
                ) {
                    Text(text = stringResource(MR.strings.action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissRequest) {
                    Text(text = stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}
