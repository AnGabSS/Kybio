package mihon.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.core.sync.FirstSyncResolution
import mihon.core.sync.SnapshotSummary
import mihon.core.sync.SyncError
import mihon.core.sync.SyncTrigger
import mihon.core.sync.SyncUiState
import mihon.core.sync.storage.RemoteVersionInfo
import mihon.desktop.DesktopAppContainer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.WeakHashMap

private val SYNC_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
private val PT_BR_LOCALE: Locale = Locale.forLanguageTag("pt-BR")
private const val MAX_DISPLAYED_CLOUD_VERSIONS = 5

private class CloudSyncOperationState {
    val isConnecting = MutableStateFlow(false)
    val isActionBusy = MutableStateFlow(false)
}

private val operationStates = WeakHashMap<DesktopAppContainer, CloudSyncOperationState>()

private fun DesktopAppContainer.syncOperationState(): CloudSyncOperationState = synchronized(operationStates) {
    operationStates.getOrPut(this) { CloudSyncOperationState() }
}

enum class SyncBadgeMode {
    HIDDEN,
    SYNCING,
    ERROR,
}

fun syncBadgeModeFor(state: SyncUiState): SyncBadgeMode = when (state) {
    SyncUiState.Disconnected,
    is SyncUiState.Idle,
    -> SyncBadgeMode.HIDDEN

    SyncUiState.Syncing -> SyncBadgeMode.SYNCING

    is SyncUiState.Error,
    is SyncUiState.NeedsFirstSyncChoice,
    -> SyncBadgeMode.ERROR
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

/**
 * Runs a sync action on the app scope unless another one or a sign-in is in progress, then shows the message it
 * returns. Shared so actions outside the cloud card are blocked by the same busy state.
 */
private fun DesktopAppContainer.launchCloudSyncAction(
    showMessage: (String) -> Unit,
    block: suspend () -> String?,
) {
    val opState = syncOperationState()
    if (opState.isConnecting.value || syncCoordinator.state.value is SyncUiState.Syncing) return
    if (!opState.isActionBusy.compareAndSet(false, true)) return
    scope.launch {
        try {
            val message = block()
            if (message != null) {
                withContext(Dispatchers.Main) { showMessage(message) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = formatSyncFailure(
                syncState = syncCoordinator.state.value,
                error = e,
                fallbackPrefix = "Erro na operação de sincronização",
            )
            withContext(Dispatchers.Main) { showMessage(failure) }
        } finally {
            opState.isActionBusy.value = false
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CloudSyncSettingsCard(
    container: DesktopAppContainer,
    onShowMessage: (String) -> Unit,
) {
    val latestShowMessage by rememberUpdatedState(onShowMessage)
    val syncState by container.syncCoordinator.state.collectAsState()
    val opState = remember(container) { container.syncOperationState() }
    val isConnecting by opState.isConnecting.collectAsState()
    val isActionBusy by opState.isActionBusy.collectAsState()

    val connectedEmailPref = remember(container) { container.syncPreferences.connectedEmail() }
    val connectedEmail by connectedEmailPref.changes().collectAsState(initial = connectedEmailPref.get())
    val autoSyncPref = remember(container) { container.syncPreferences.autoSyncEnabled() }
    val autoSyncEnabled by autoSyncPref.changes().collectAsState(initial = autoSyncPref.get())
    val lastSyncPref = remember(container) { container.syncPreferences.lastSyncAt() }
    val lastSyncAtEpochMs by lastSyncPref.changes().collectAsState(initial = lastSyncPref.get())

    var showVersionHistoryDialog by remember { mutableStateOf(false) }
    var showDisconnectDialog by remember { mutableStateOf(false) }
    var showManualFirstSyncDialog by remember { mutableStateOf(false) }

    val isSyncBusy = isConnecting || isActionBusy || syncState is SyncUiState.Syncing

    suspend fun showMessageOnMain(message: String) {
        withContext(Dispatchers.Main) {
            latestShowMessage(message)
        }
    }

    fun connectGoogleAccount() {
        if (!container.isCloudSyncConfigured || isActionBusy || syncState is SyncUiState.Syncing) return
        if (!opState.isConnecting.compareAndSet(false, true)) return
        // Launch on app scope so leaving Settings during OAuth sign-in does not cancel the flow.
        container.scope.launch {
            try {
                val signInResult = container.desktopGoogleAuthProvider.signIn()
                val message = signInResult.fold(
                    onSuccess = { tokens ->
                        container.syncCoordinator.onConnected(tokens.accountEmail)
                        when (val afterConnect = container.syncCoordinator.state.value) {
                            is SyncUiState.Idle -> "Google Drive conectado e sincronizado"
                            is SyncUiState.NeedsFirstSyncChoice ->
                                "Conta conectada. Escolha como combinar seus dados."
                            is SyncUiState.Error -> syncErrorMessage(afterConnect.error, afterConnect.message)
                            else -> "Conta Google conectada"
                        }
                    },
                    onFailure = { error ->
                        val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName.orEmpty()
                        "Falha ao conectar: $detail"
                    },
                )
                showMessageOnMain(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty()
                showMessageOnMain("Falha ao conectar: $detail")
            } finally {
                opState.isConnecting.value = false
            }
        }
    }

    fun launchSyncAction(
        block: suspend () -> String?,
    ) {
        container.launchCloudSyncAction(showMessage = { latestShowMessage(it) }, block = block)
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.CloudSync,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Sincronização na Nuvem (Google Drive)",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (syncState is SyncUiState.Disconnected) {
                Text(
                    text = "Sincronize biblioteca, categorias, capítulos lidos, histórico, fontes e " +
                        "preferências entre aparelhos usando a pasta privada do seu Google Drive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!container.isCloudSyncConfigured) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Sincronização com o Google Drive indisponível nesta compilação " +
                                "(credenciais OAuth não configuradas).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                Button(
                    enabled = container.isCloudSyncConfigured && !isConnecting,
                    onClick = ::connectGoogleAccount,
                ) {
                    if (isConnecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Cloud,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (isConnecting) "Aguardando navegador..." else "Conectar com Google Drive")
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = connectedEmail.ifBlank { "Conta Google conectada" },
                        style = MaterialTheme.typography.bodyLarge,
                    )

                    when (val state = syncState) {
                        SyncUiState.Syncing -> {
                            Text(
                                text = "Sincronizando com o Google Drive...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                            )
                        }

                        is SyncUiState.Idle -> {
                            val effectiveLastSync = state.lastSyncAtEpochMs.takeIf { it > 0L } ?: lastSyncAtEpochMs
                            val statusText = buildString {
                                if (effectiveLastSync > 0L) {
                                    append("Última sincronização: ${formatSyncTimestamp(effectiveLastSync)}")
                                } else {
                                    append("Ainda não sincronizado")
                                }
                                if (state.hasPendingChanges) {
                                    append(" • Alterações pendentes")
                                }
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "Foram encontrados dados neste aparelho e na nuvem. " +
                                            "Escolha como combinar sua biblioteca para continuar sincronizando.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Button(
                                        enabled = !isSyncBusy,
                                        onClick = { showManualFirstSyncDialog = true },
                                    ) {
                                        Text("Escolher como sincronizar")
                                    }
                                }
                            }
                        }

                        is SyncUiState.Error -> {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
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
                                            text = "Há alterações locais aguardando envio.",
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                    if (state.error == SyncError.AUTH_EXPIRED && container.isCloudSyncConfigured) {
                                        Button(
                                            enabled = !isSyncBusy,
                                            onClick = ::connectGoogleAccount,
                                        ) {
                                            Text(if (isConnecting) "Aguardando navegador..." else "Reconectar conta")
                                        }
                                    }
                                }
                            }
                        }

                        SyncUiState.Disconnected -> Unit
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Sincronização automática",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "Sincroniza ao abrir o app, ao sair do leitor e após alterações na biblioteca.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = autoSyncEnabled,
                        onCheckedChange = { enabled -> autoSyncPref.set(enabled) },
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !isSyncBusy,
                        onClick = {
                            launchSyncAction {
                                container.syncCoordinator.syncNow(SyncTrigger.MANUAL).fold(
                                    onSuccess = {
                                        if (container.syncCoordinator.state.value is SyncUiState.Idle) {
                                            "Sincronização concluída"
                                        } else {
                                            null
                                        }
                                    },
                                    onFailure = { error ->
                                        formatSyncFailure(
                                            syncState = container.syncCoordinator.state.value,
                                            error = error,
                                            fallbackPrefix = "Falha ao sincronizar",
                                        )
                                    },
                                )
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Sincronizar agora")
                    }

                    FilledTonalButton(
                        enabled = !isSyncBusy,
                        onClick = { showVersionHistoryDialog = true },
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Restaurar versão anterior")
                    }

                    OutlinedButton(
                        enabled = !isSyncBusy,
                        onClick = { showDisconnectDialog = true },
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudOff,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Desconectar")
                    }
                }
            }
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
                    container.syncCoordinator.resolveFirstSync(resolution).fold(
                        onSuccess = { "Sincronização inicial concluída" },
                        onFailure = { error ->
                            formatSyncFailure(
                                syncState = container.syncCoordinator.state.value,
                                error = error,
                                fallbackPrefix = "Falha ao sincronizar",
                            )
                        },
                    )
                }
            },
            onDismiss = { showManualFirstSyncDialog = false },
        )
    }

    if (showVersionHistoryDialog) {
        CloudVersionHistoryDialog(
            container = container,
            onDismiss = { showVersionHistoryDialog = false },
            onRestoreVersion = { versionId, onFinished ->
                launchSyncAction {
                    try {
                        container.syncCoordinator.restoreCloudVersion(versionId).fold(
                            onSuccess = {
                                withContext(Dispatchers.Main) {
                                    onFinished(true)
                                }
                                "Versão restaurada com sucesso"
                            },
                            onFailure = { error ->
                                withContext(Dispatchers.Main) {
                                    onFinished(false)
                                }
                                formatSyncFailure(
                                    syncState = container.syncCoordinator.state.value,
                                    error = error,
                                    fallbackPrefix = "Falha ao restaurar versão",
                                )
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            onFinished(false)
                        }
                        formatSyncFailure(
                            syncState = container.syncCoordinator.state.value,
                            error = e,
                            fallbackPrefix = "Falha ao restaurar versão",
                        )
                    }
                }
            },
            isRestoring = isSyncBusy,
        )
    }

    if (showDisconnectDialog) {
        AlertDialog(
            onDismissRequest = { showDisconnectDialog = false },
            title = { Text("Desconectar Google Drive?") },
            text = {
                Text(
                    "Sua biblioteca e progresso neste aparelho serão mantidos, mas a sincronização " +
                        "com o Google Drive será interrompida.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDisconnectDialog = false
                        launchSyncAction {
                            disconnectCloudSync(
                                disconnectOAuth = { container.googleOAuthClient.disconnect() },
                                onCoordinatorDisconnected = { container.syncCoordinator.onDisconnected() },
                            )
                            "Google Drive desconectado"
                        }
                    },
                ) {
                    Text("Desconectar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }
}

/**
 * Actions that overwrite the library on one side, kept apart from everyday sync controls. Shows nothing while
 * disconnected.
 */
@Composable
fun CloudSyncDangerActions(
    container: DesktopAppContainer,
    onShowMessage: (String) -> Unit,
) {
    val latestShowMessage by rememberUpdatedState(onShowMessage)
    val syncState by container.syncCoordinator.state.collectAsState()
    val opState = remember(container) { container.syncOperationState() }
    val isConnecting by opState.isConnecting.collectAsState()
    val isActionBusy by opState.isActionBusy.collectAsState()
    var showForcePushDialog by remember { mutableStateOf(false) }
    var showForcePullDialog by remember { mutableStateOf(false) }

    if (syncState is SyncUiState.Disconnected) return
    val isSyncBusy = isConnecting || isActionBusy || syncState is SyncUiState.Syncing

    fun launchSyncAction(
        block: suspend () -> String?,
    ) {
        container.launchCloudSyncAction(showMessage = { latestShowMessage(it) }, block = block)
    }

    DangerActionRow(
        title = "Substituir a nuvem pelos dados deste PC",
        description = "A versão anterior continua disponível no histórico da nuvem.",
        actionLabel = "Forçar envio",
        enabled = !isSyncBusy,
        onAction = { showForcePushDialog = true },
    )
    DangerActionRow(
        title = "Substituir este PC pelos dados da nuvem",
        description = "Um backup de segurança local é criado antes.",
        actionLabel = "Forçar download",
        enabled = !isSyncBusy,
        onAction = { showForcePullDialog = true },
    )

    if (showForcePushDialog) {
        AlertDialog(
            onDismissRequest = { showForcePushDialog = false },
            title = { Text("Forçar envio para a nuvem?") },
            text = {
                Text(
                    "Isso substituirá os dados atuais no Google Drive pelos dados deste aparelho. " +
                        "A versão anterior continuará disponível no histórico da nuvem.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showForcePushDialog = false
                        launchSyncAction {
                            container.syncCoordinator.forcePush().fold(
                                onSuccess = { "Dados deste aparelho enviados para a nuvem" },
                                onFailure = { error ->
                                    formatSyncFailure(
                                        syncState = container.syncCoordinator.state.value,
                                        error = error,
                                        fallbackPrefix = "Falha ao enviar dados",
                                    )
                                },
                            )
                        }
                    },
                ) {
                    Text("Forçar envio")
                }
            },
            dismissButton = {
                TextButton(onClick = { showForcePushDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }

    if (showForcePullDialog) {
        AlertDialog(
            onDismissRequest = { showForcePullDialog = false },
            title = { Text("Forçar download da nuvem?") },
            text = {
                Text(
                    "Isso substituirá os dados deste aparelho pela versão salva no Google Drive. " +
                        "Um backup de segurança local será criado antes da restauração.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showForcePullDialog = false
                        launchSyncAction {
                            container.syncCoordinator.forcePull().fold(
                                onSuccess = { "Dados restaurados a partir da nuvem" },
                                onFailure = { error ->
                                    formatSyncFailure(
                                        syncState = container.syncCoordinator.state.value,
                                        error = error,
                                        fallbackPrefix = "Falha ao baixar dados",
                                    )
                                },
                            )
                        }
                    },
                ) {
                    Text("Forçar download")
                }
            },
            dismissButton = {
                TextButton(onClick = { showForcePullDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }
}

/** One-glance sync status for the top of Settings. */
@Composable
fun CloudSyncStatusTile(
    container: DesktopAppContainer,
    onManage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val syncState by container.syncCoordinator.state.collectAsState()
    val lastSyncPref = remember(container) { container.syncPreferences.lastSyncAt() }
    val lastSyncAtEpochMs by lastSyncPref.changes().collectAsState(initial = lastSyncPref.get())

    val (headline, detail) = when (val state = syncState) {
        SyncUiState.Disconnected -> "Desconectada" to "Conecte o Google Drive para sincronizar aparelhos"
        SyncUiState.Syncing -> "Sincronizando..." to "Google Drive"
        is SyncUiState.Idle -> {
            val lastSync = state.lastSyncAtEpochMs.takeIf { it > 0L } ?: lastSyncAtEpochMs
            val headlineText = if (state.hasPendingChanges) "Alterações pendentes" else "Sincronizada"
            val detailText = if (lastSync > 0L) {
                "Última sincronização: ${formatSyncTimestamp(lastSync)}"
            } else {
                "Ainda não sincronizado"
            }
            headlineText to detailText
        }
        is SyncUiState.NeedsFirstSyncChoice -> "Precisa de atenção" to "Escolha como combinar seus dados"
        is SyncUiState.Error -> "Precisa de atenção" to syncErrorMessage(state.error, state.message)
    }
    val needsAttention = syncState is SyncUiState.Error || syncState is SyncUiState.NeedsFirstSyncChoice

    SettingsStatusTile(
        label = "Nuvem",
        headline = headline,
        detail = detail,
        actionLabel = if (syncState is SyncUiState.Disconnected) "Conectar" else "Gerenciar",
        onAction = onManage,
        highlightError = needsAttention,
        modifier = modifier,
    )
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
        title = { Text("Primeira sincronização") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Encontramos dados neste aparelho e no Google Drive. Escolha como deseja continuar:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SnapshotSummaryBox(
                        title = "Neste aparelho",
                        summary = local,
                        modifier = Modifier.weight(1f),
                    )
                    SnapshotSummaryBox(
                        title = "Na nuvem",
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
                        Text("Mesclar os dois (Recomendado)")
                    }
                    OutlinedButton(
                        enabled = !submitted,
                        onClick = { submit(FirstSyncResolution.USE_REMOTE) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Usar o da nuvem")
                    }
                    OutlinedButton(
                        enabled = !submitted,
                        onClick = { submit(FirstSyncResolution.USE_LOCAL) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Enviar deste aparelho")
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
                Text("Decidir depois")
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
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = "${summary.favoriteCount} mangá(s)",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "${summary.readChapterCount} capítulo(s) lido(s)",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "${summary.categoryCount} categoria(s)",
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
private fun CloudVersionHistoryDialog(
    container: DesktopAppContainer,
    isRestoring: Boolean,
    onDismiss: () -> Unit,
    onRestoreVersion: (versionId: String, onFinished: (Boolean) -> Unit) -> Unit,
) {
    var isLoading by remember { mutableStateOf(true) }
    var versions by remember { mutableStateOf<List<RemoteVersionInfo>>(emptyList()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var pendingRestoreVersion by remember { mutableStateOf<RemoteVersionInfo?>(null) }

    LaunchedEffect(container) {
        isLoading = true
        loadError = null
        container.syncCoordinator.listCloudVersions()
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
        title = { Text("Restaurar versão anterior") },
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
                                text = "Carregando versões salvas na nuvem...",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    loadError != null -> {
                        Text(
                            text = "Não foi possível carregar o histórico: $loadError",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    versions.isEmpty() -> {
                        Text(
                            text = "Nenhuma versão anterior encontrada no Google Drive.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    else -> {
                        Text(
                            text = "Selecione uma das últimas versões salvas na nuvem. " +
                                "Um backup de segurança local será criado antes da restauração.",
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
                                            text = formatFileSize(version.sizeBytes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    FilledTonalButton(
                                        enabled = !isRestoring,
                                        onClick = { pendingRestoreVersion = version },
                                    ) {
                                        Text("Restaurar")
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
                Text("Fechar")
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
            title = { Text("Confirmar restauração") },
            text = {
                Text(
                    "Restaurar a versão de $versionDateLabel (${formatFileSize(version.sizeBytes)})? " +
                        "Ela substituirá os dados atuais neste aparelho e na nuvem.",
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
                    Text(if (isRestoring) "Restaurando..." else "Restaurar")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isRestoring,
                    onClick = { pendingRestoreVersion = null },
                ) {
                    Text("Cancelar")
                }
            },
        )
    }
}

internal fun formatSyncFailure(
    syncState: SyncUiState,
    error: Throwable,
    fallbackPrefix: String,
): String {
    val errorState = syncState as? SyncUiState.Error
    if (errorState != null) {
        return syncErrorMessage(errorState.error, errorState.message)
    }
    val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName.orEmpty()
    return if (detail.isNotBlank()) "$fallbackPrefix: $detail" else "$fallbackPrefix."
}

internal fun syncErrorMessage(error: SyncError, detail: String): String = when (error) {
    SyncError.AUTH_EXPIRED ->
        "Sessão do Google expirada. Reconecte sua conta para voltar a sincronizar."
    SyncError.NETWORK_UNAVAILABLE ->
        "Sem conexão com a internet ou Google Drive indisponível. " +
            "Suas alterações serão sincronizadas quando a conexão voltar."
    SyncError.CORRUPTED_REMOTE ->
        "Os dados na nuvem parecem corrompidos. Restaure uma versão anterior ou force o envio deste aparelho."
    SyncError.UNSUPPORTED_SCHEMA ->
        "Os dados na nuvem foram criados por uma versão mais nova do Kybio. " +
            "Atualize o aplicativo para sincronizar."
    SyncError.UNKNOWN ->
        if (detail.isNotBlank()) "Erro ao sincronizar: $detail" else "Erro desconhecido ao sincronizar."
}

private fun formatSyncTimestamp(epochMs: Long): String {
    return Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .format(SYNC_TIMESTAMP_FORMATTER)
}

private fun formatFileSize(sizeBytes: Long): String {
    if (sizeBytes < 1024L) return "$sizeBytes B"
    val kib = sizeBytes / 1024.0
    if (kib < 1024.0) return String.format(PT_BR_LOCALE, "%.0f KB", kib)
    val mib = kib / 1024.0
    return String.format(PT_BR_LOCALE, "%.1f MB", mib)
}
