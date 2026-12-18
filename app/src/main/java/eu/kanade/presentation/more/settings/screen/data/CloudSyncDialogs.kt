package eu.kanade.presentation.more.settings.screen.data

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mihon.core.sync.FirstSyncResolution
import mihon.core.sync.SnapshotSummary
import mihon.core.sync.SyncError
import mihon.core.sync.SyncUiState
import mihon.core.sync.storage.RemoteVersionInfo
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Error
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.TextButton
import tachiyomi.presentation.core.i18n.stringResource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val SYNC_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
private const val MAX_DISPLAYED_CLOUD_VERSIONS = 5

enum class AndroidSyncBadgeMode {
    HIDDEN,
    SYNCING,
    ERROR,
}

fun syncBadgeModeFor(state: SyncUiState): AndroidSyncBadgeMode = when (state) {
    SyncUiState.Disconnected,
    is SyncUiState.Idle,
    -> AndroidSyncBadgeMode.HIDDEN

    SyncUiState.Syncing -> AndroidSyncBadgeMode.SYNCING

    is SyncUiState.Error,
    is SyncUiState.NeedsFirstSyncChoice,
    -> AndroidSyncBadgeMode.ERROR
}

internal suspend fun disconnectCloudSync(
    disconnectOAuth: suspend () -> Unit,
    onCoordinatorDisconnected: suspend () -> Unit,
) {
    try {
        disconnectOAuth()
    } finally {
        withContext(NonCancellable) {
            onCoordinatorDisconnected()
        }
    }
}

@Composable
fun AndroidSyncStatusBanner(
    state: SyncUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mode = syncBadgeModeFor(state)
    if (mode == AndroidSyncBadgeMode.HIDDEN) return

    val isError = mode == AndroidSyncBadgeMode.ERROR
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val label = when {
        mode == AndroidSyncBadgeMode.SYNCING -> stringResource(MR.strings.sync_status_syncing)
        state is SyncUiState.NeedsFirstSyncChoice -> stringResource(MR.strings.sync_status_action_required)
        else -> stringResource(MR.strings.sync_status_error)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(containerColor)
            .clickable(role = Role.Button, onClick = onClick)
            .then(modifier)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mode == AndroidSyncBadgeMode.SYNCING) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                color = contentColor,
                strokeWidth = 2.dp,
            )
        } else {
            Icon(
                imageVector = MaterialSymbols.Rounded.Error,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            color = contentColor,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun FirstSyncChoiceDialog(
    local: SnapshotSummary,
    remote: SnapshotSummary,
    onChoose: (FirstSyncResolution) -> Unit,
    onDismiss: () -> Unit,
) {
    var submitted by remember { mutableStateOf(false) }

    fun submit(resolution: FirstSyncResolution) {
        if (submitted) return
        submitted = true
        onChoose(resolution)
    }

    AlertDialog(
        onDismissRequest = { if (!submitted) onDismiss() },
        title = { Text(stringResource(MR.strings.sync_first_sync_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(MR.strings.sync_first_sync_message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SnapshotSummaryBox(
                        title = stringResource(MR.strings.sync_first_sync_this_device),
                        summary = local,
                        modifier = Modifier.weight(1f),
                    )
                    SnapshotSummaryBox(
                        title = stringResource(MR.strings.sync_first_sync_cloud),
                        summary = remote,
                        modifier = Modifier.weight(1f),
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !submitted,
                        onClick = { submit(FirstSyncResolution.MERGE) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(MR.strings.sync_first_sync_merge))
                    }
                    OutlinedButton(
                        enabled = !submitted,
                        onClick = { submit(FirstSyncResolution.USE_REMOTE) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(MR.strings.sync_first_sync_use_remote))
                    }
                    OutlinedButton(
                        enabled = !submitted,
                        onClick = { submit(FirstSyncResolution.USE_LOCAL) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(MR.strings.sync_first_sync_use_local))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                enabled = !submitted,
                onClick = onDismiss,
            ) {
                Text(stringResource(MR.strings.sync_first_sync_decide_later))
            }
        },
    )
}

@Composable
private fun SnapshotSummaryBox(
    title: String,
    summary: SnapshotSummary,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(MR.strings.sync_first_sync_summary_mangas, summary.favoriteCount),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(MR.strings.sync_first_sync_summary_chapters, summary.readChapterCount),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(MR.strings.sync_first_sync_summary_categories, summary.categoryCount),
                style = MaterialTheme.typography.bodySmall,
            )
            if (summary.updatedAtEpochMs > 0L) {
                Text(
                    text = formatSyncTimestamp(summary.updatedAtEpochMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun CloudVersionHistoryDialog(
    listVersions: suspend () -> Result<List<RemoteVersionInfo>>,
    isRestoring: Boolean,
    onDismiss: () -> Unit,
    onRestoreVersion: (versionId: String, onFinished: (Boolean) -> Unit) -> Unit,
) {
    var isLoading by remember { mutableStateOf(true) }
    var versions by remember { mutableStateOf<List<RemoteVersionInfo>>(emptyList()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var pendingRestoreVersion by remember { mutableStateOf<RemoteVersionInfo?>(null) }

    LaunchedEffect(Unit) {
        isLoading = true
        loadError = null
        listVersions()
            .onSuccess { list ->
                versions = list.take(MAX_DISPLAYED_CLOUD_VERSIONS)
            }
            .onFailure { error ->
                loadError = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName
            }
        isLoading = false
    }

    AlertDialog(
        onDismissRequest = { if (!isRestoring) onDismiss() },
        title = { Text(stringResource(MR.strings.pref_cloud_sync_restore_version)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    isLoading -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = stringResource(MR.strings.sync_history_loading),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    loadError != null -> {
                        Text(
                            text = stringResource(MR.strings.sync_history_load_error, loadError.orEmpty()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    versions.isEmpty() -> {
                        Text(
                            text = stringResource(MR.strings.sync_history_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    else -> {
                        Text(
                            text = stringResource(MR.strings.sync_history_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        versions.forEach { version ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = if (version.modifiedAtEpochMs > 0L) {
                                                formatSyncTimestamp(version.modifiedAtEpochMs)
                                            } else {
                                                version.fileName
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text(
                                            text = formatCloudVersionSize(version.sizeBytes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    FilledTonalButton(
                                        enabled = !isRestoring,
                                        onClick = { pendingRestoreVersion = version },
                                    ) {
                                        Text(stringResource(MR.strings.sync_history_restore))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                enabled = !isRestoring,
                onClick = onDismiss,
            ) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )

    pendingRestoreVersion?.let { version ->
        val versionDateLabel = if (version.modifiedAtEpochMs > 0L) {
            formatSyncTimestamp(version.modifiedAtEpochMs)
        } else {
            version.fileName
        }
        AlertDialog(
            onDismissRequest = { if (!isRestoring) pendingRestoreVersion = null },
            title = { Text(stringResource(MR.strings.sync_history_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        MR.strings.sync_history_confirm_message,
                        versionDateLabel,
                        formatCloudVersionSize(version.sizeBytes),
                    ),
                )
            },
            confirmButton = {
                Button(
                    enabled = !isRestoring,
                    onClick = {
                        onRestoreVersion(version.versionId) { succeeded ->
                            pendingRestoreVersion = null
                            if (succeeded) {
                                onDismiss()
                            }
                        }
                    },
                ) {
                    Text(
                        stringResource(
                            if (isRestoring) {
                                MR.strings.sync_history_restoring
                            } else {
                                MR.strings.sync_history_restore
                            },
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isRestoring,
                    onClick = { pendingRestoreVersion = null },
                ) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}

@Composable
fun DisconnectCloudSyncDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.sync_disconnect_title)) },
        text = { Text(stringResource(MR.strings.sync_disconnect_message)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(MR.strings.pref_cloud_sync_disconnect))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
fun ForcePushCloudSyncDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.sync_force_push_title)) },
        text = { Text(stringResource(MR.strings.sync_force_push_message)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(MR.strings.pref_cloud_sync_force_push))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
fun ForcePullCloudSyncDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.sync_force_pull_title)) },
        text = { Text(stringResource(MR.strings.sync_force_pull_message)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(MR.strings.pref_cloud_sync_force_pull))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
fun syncErrorMessage(error: SyncError, detail: String): String = when (error) {
    SyncError.AUTH_EXPIRED -> stringResource(MR.strings.sync_error_auth_expired)
    SyncError.NETWORK_UNAVAILABLE -> stringResource(MR.strings.sync_error_network_unavailable)
    SyncError.CORRUPTED_REMOTE -> stringResource(MR.strings.sync_error_corrupted_remote)
    SyncError.UNSUPPORTED_SCHEMA -> stringResource(MR.strings.sync_error_unsupported_schema)
    SyncError.UNKNOWN -> {
        if (detail.isNotBlank()) {
            stringResource(MR.strings.sync_failed, detail)
        } else {
            stringResource(MR.strings.sync_error_unknown)
        }
    }
}

fun formatSyncTimestamp(epochMs: Long): String {
    return Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .format(SYNC_TIMESTAMP_FORMATTER)
}

private fun formatCloudVersionSize(sizeBytes: Long): String {
    if (sizeBytes < 1024L) return "$sizeBytes B"
    val kib = sizeBytes / 1024.0
    if (kib < 1024.0) return String.format(Locale.getDefault(), "%.0f KB", kib)
    val mib = kib / 1024.0
    return String.format(Locale.getDefault(), "%.1f MB", mib)
}
