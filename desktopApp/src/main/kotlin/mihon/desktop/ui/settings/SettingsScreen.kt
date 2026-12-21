package mihon.desktop.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Cookie
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.backup.BackupProgressListener
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.desktop.DesktopAppContainer
import mihon.desktop.ui.components.DesktopVerticalScrollbar
import mihon.desktop.ui.language.LanguagePriorityEditor
import mihon.desktop.ui.util.FileDialogs
import mihon.domain.discover.hideHentaiPreference
import mihon.domain.discover.hideViolencePreference
import okio.Path.Companion.toOkioPath
import tachiyomi.core.common.storage.JvmPlatformFile
import java.io.File
import java.text.Normalizer

/** Below this width the section index is hidden so the settings keep a readable column. */
private val INDEX_MIN_WINDOW_WIDTH = 900.dp

private enum class SettingsSection(
    val title: String,
    /** Extra words the search matches, for settings people know by another name. */
    val keywords: String,
) {
    APPEARANCE("Aparência", "tema escuro claro cores"),
    CONTENT("Conteúdo e idiomas", "idioma idiomas fontes filtro filtros +18 hentai nsfw adulto violência gore"),
    CLOUD("Nuvem e backup", "google drive sincronizar sincronização backup tachibk exportar restaurar versão"),
    FOLDERS("Pastas", "pasta pastas dados mangás locais armazenamento storage abrir"),
    SITE_ACCESS("Acesso a sites", "rede cookie cookies cloudflare cf_clearance user-agent navegador site"),
    DANGER("Zona de risco", "forçar envio download substituir limpar apagar cookies"),
    ;

    fun matches(query: String): Boolean {
        val words = normalizeForSearch(query).split(' ').filter { it.isNotBlank() }
        val searchable = normalizeForSearch("$title $keywords")
        return words.all { it in searchable }
    }
}

private fun normalizeForSearch(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
    .replace(Regex("\\p{Mn}+"), "")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    container: DesktopAppContainer,
    darkTheme: Boolean,
    onDarkThemeChange: (Boolean) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()

    var isBackupBusy by remember { mutableStateOf(false) }
    var restoreProgress by remember { mutableFloatStateOf(0f) }
    var restoreStatusText by remember { mutableStateOf<String?>(null) }

    var userAgent by remember { mutableStateOf(container.networkPreferences.defaultUserAgent.get()) }
    var cookieUrl by remember { mutableStateOf("") }
    var cookieHeader by remember { mutableStateOf("") }
    var showClearCookiesDialog by remember { mutableStateOf(false) }

    val localMangaDir = remember(container) { File(container.paths.storageDir, "local") }
    val hideHentaiPref = remember(container) { hideHentaiPreference(container.preferenceStore) }
    val hideViolencePref = remember(container) { hideViolencePreference(container.preferenceStore) }
    val hideHentai by hideHentaiPref.changes().collectAsState(initial = hideHentaiPref.get())
    val hideViolence by hideViolencePref.changes().collectAsState(initial = hideViolencePref.get())
    val scrollState = rememberScrollState()

    var searchQuery by remember { mutableStateOf("") }
    val visibleSections = SettingsSection.entries.filter { it.matches(searchQuery) }
    val sectionOffsets = remember { mutableStateMapOf<SettingsSection, Int>() }
    val currentSection by remember(searchQuery) {
        derivedStateOf {
            visibleSections.lastOrNull { section ->
                val offset = sectionOffsets[section] ?: return@lastOrNull false
                offset <= scrollState.value + 1
            } ?: visibleSections.firstOrNull()
        }
    }

    fun scrollTo(section: SettingsSection) {
        val offset = sectionOffsets[section] ?: return
        scope.launch { scrollState.animateScrollTo(offset) }
    }

    @Composable
    fun Section(section: SettingsSection, content: @Composable () -> Unit) {
        if (section !in visibleSections) return
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { sectionOffsets[section] = it.positionInParent().y.toInt() },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = section.title,
                style = MaterialTheme.typography.titleLarge,
                color = if (section == SettingsSection.DANGER) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            content()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val showIndex = maxWidth >= INDEX_MIN_WINDOW_WIDTH

        Row(modifier = Modifier.fillMaxSize()) {
            if (showIndex) {
                Column(
                    modifier = Modifier
                        .width(260.dp)
                        .fillMaxHeight()
                        .padding(start = 16.dp, top = 20.dp, end = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Ajustes",
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.padding(start = 8.dp, bottom = 12.dp),
                    )
                    SettingsSearchField(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    )
                    visibleSections.forEach { section ->
                        NavigationDrawerItem(
                            label = {
                                Text(
                                    text = section.title,
                                    color = if (section == SettingsSection.DANGER) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                            },
                            selected = section == currentSection,
                            onClick = { scrollTo(section) },
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(28.dp),
                ) {
                    if (!showIndex) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = "Ajustes",
                                style = MaterialTheme.typography.headlineMedium,
                            )
                            SettingsSearchField(
                                query = searchQuery,
                                onQueryChange = { searchQuery = it },
                                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
                            )
                        }
                    }

                    if (searchQuery.isBlank()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            CloudSyncStatusTile(
                                container = container,
                                onManage = { scrollTo(SettingsSection.CLOUD) },
                                modifier = Modifier.width(280.dp),
                            )
                            SettingsStatusTile(
                                label = "Filtros de conteúdo",
                                headline = when {
                                    hideHentai && hideViolence -> "+18 e violência ocultos"
                                    hideHentai -> "+18 oculto"
                                    hideViolence -> "Violência oculta"
                                    else -> "Tudo visível"
                                },
                                detail = "Esconde títulos e extensões sensíveis",
                                actionLabel = "Ajustar",
                                onAction = { scrollTo(SettingsSection.CONTENT) },
                                modifier = Modifier.width(280.dp),
                            )
                        }
                    }

                    if (visibleSections.isEmpty()) {
                        Text(
                            text = "Nenhum ajuste encontrado para \"$searchQuery\".",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Section(SettingsSection.APPEARANCE) {
                        SettingsSectionCard {
                            SwitchRow(
                                title = "Tema escuro",
                                description = if (darkTheme) "Ativado" else "Desativado (tema claro)",
                                checked = darkTheme,
                                onCheckedChange = onDarkThemeChange,
                            )
                        }
                    }

                    Section(SettingsSection.CONTENT) {
                        SettingsSectionCard(title = "Filtros de conteúdo") {
                            SwitchRow(
                                title = "Ocultar conteúdo sexual (+18)",
                                description = "Esconde títulos e extensões com conteúdo sexual explícito " +
                                    "(hentai, eroge, NSFW).",
                                checked = hideHentai,
                                onCheckedChange = { enabled ->
                                    hideHentaiPref.set(enabled)
                                    container.syncCoordinator.markLocalDirty()
                                },
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            SwitchRow(
                                title = "Ocultar violência extrema / gore",
                                description = "Esconde mangás marcados com gore, tortura ou violência extrema.",
                                checked = hideViolence,
                                onCheckedChange = { enabled ->
                                    hideViolencePref.set(enabled)
                                    container.syncCoordinator.markLocalDirty()
                                },
                            )
                        }
                        SettingsSectionCard(title = "Idiomas") {
                            LanguagePriorityEditor(container)
                        }
                    }

                    Section(SettingsSection.CLOUD) {
                        CloudSyncSettingsCard(
                            container = container,
                            onShowMessage = onShowMessage,
                        )

                        SettingsSectionCard(title = "Backup em arquivo") {
                            Text(
                                text = "Salva uma cópia da biblioteca, categorias, capítulos lidos e histórico num " +
                                    "arquivo .tachibk, que também abre no Kybio do Android.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(
                                    enabled = !isBackupBusy,
                                    onClick = {
                                        scope.launch {
                                            val defaultName = BackupCreator.getFilename(
                                                container.backupAppInfo.applicationId,
                                            )
                                            val targetFile = FileDialogs.chooseSaveFile(
                                                title = "Exportar backup (.tachibk)",
                                                defaultFileName = defaultName,
                                                extension = "tachibk",
                                            ) ?: return@launch

                                            isBackupBusy = true
                                            try {
                                                withContext(Dispatchers.IO) {
                                                    targetFile.parentFile?.mkdirs()
                                                    if (!targetFile.exists()) {
                                                        targetFile.createNewFile()
                                                    }
                                                    val platformFile = JvmPlatformFile(targetFile.toOkioPath())
                                                    container.backupCreator.backup(platformFile, BackupOptions())
                                                }
                                                onShowMessage("Backup exportado: ${targetFile.name}")
                                            } catch (e: Exception) {
                                                onShowMessage(
                                                    "Falha ao exportar backup: ${e.message ?: e::class.simpleName}",
                                                )
                                            } finally {
                                                isBackupBusy = false
                                            }
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Backup,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Exportar backup")
                                }

                                FilledTonalButton(
                                    enabled = !isBackupBusy,
                                    onClick = {
                                        scope.launch {
                                            val sourceFile = FileDialogs.chooseOpenFile(
                                                title = "Restaurar backup (.tachibk)",
                                                extensions = listOf("tachibk", "gz"),
                                            ) ?: return@launch

                                            isBackupBusy = true
                                            restoreProgress = 0f
                                            restoreStatusText = "Validando backup..."
                                            try {
                                                val platformFile = JvmPlatformFile(sourceFile.toOkioPath())
                                                val validation = withContext(Dispatchers.IO) {
                                                    container.backupFileValidator.validate(platformFile)
                                                }

                                                var restoreErrors = 0
                                                val listener = object : BackupProgressListener {
                                                    override fun onRestoreProgress(
                                                        content: String,
                                                        progress: Int,
                                                        maxAmount: Int,
                                                        isSync: Boolean,
                                                    ) {
                                                        restoreProgress = if (maxAmount > 0) {
                                                            (progress.toFloat() / maxAmount.toFloat()).coerceIn(0f, 1f)
                                                        } else {
                                                            0f
                                                        }
                                                        restoreStatusText =
                                                            "Restaurando ($progress/$maxAmount): $content"
                                                    }

                                                    override fun onRestoreComplete(
                                                        time: Long,
                                                        errorCount: Int,
                                                        path: String?,
                                                        file: String?,
                                                        isSync: Boolean,
                                                    ) {
                                                        restoreErrors = errorCount
                                                    }
                                                }

                                                withContext(Dispatchers.IO) {
                                                    val restorer = container.createBackupRestorer(
                                                        progressListener = listener,
                                                    )
                                                    restorer.restore(platformFile, RestoreOptions())
                                                }
                                                container.syncCoordinator.markLocalDirty()

                                                val summary = buildString {
                                                    append("Backup restaurado com sucesso")
                                                    if (validation.missingSources.isNotEmpty()) {
                                                        append(
                                                            " • ${validation.missingSources.size} fonte(s) não instalada(s)",
                                                        )
                                                    }
                                                    if (restoreErrors > 0) {
                                                        append(" • $restoreErrors erro(s)")
                                                    }
                                                }
                                                onShowMessage(summary)
                                            } catch (e: Exception) {
                                                onShowMessage(
                                                    "Falha ao restaurar backup: ${e.message ?: e::class.simpleName}",
                                                )
                                            } finally {
                                                isBackupBusy = false
                                                restoreStatusText = null
                                            }
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Restore,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Restaurar de arquivo")
                                }
                            }

                            if (restoreStatusText != null) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    LinearProgressIndicator(
                                        progress = { restoreProgress },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        text = restoreStatusText.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    Section(SettingsSection.FOLDERS) {
                        SettingsSectionCard {
                            DirectoryRow(
                                label = "Dados do app",
                                path = container.paths.dataDir.absolutePath,
                                onOpen = {
                                    if (!FileDialogs.openFolderInSystemExplorer(container.paths.dataDir)) {
                                        onShowMessage("Não foi possível abrir a pasta de dados")
                                    }
                                },
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            DirectoryRow(
                                label = "Mangás locais",
                                path = localMangaDir.absolutePath,
                                onOpen = {
                                    if (!FileDialogs.openFolderInSystemExplorer(localMangaDir)) {
                                        onShowMessage("Não foi possível abrir a pasta de mangás locais")
                                    }
                                },
                            )
                        }
                    }

                    Section(SettingsSection.SITE_ACCESS) {
                        SettingsSectionCard {
                            Text(
                                text = "Use quando um site não abre ou fica pedindo verificação (Cloudflare).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Importar cookie do navegador",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            OutlinedTextField(
                                value = cookieUrl,
                                onValueChange = { cookieUrl = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Endereço do site (ex.: https://exemplo.com)") },
                            )
                            OutlinedTextField(
                                value = cookieHeader,
                                onValueChange = { cookieHeader = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Cookie (ex.: cf_clearance=...)") },
                            )
                            Button(
                                enabled = cookieUrl.isNotBlank() && cookieHeader.isNotBlank(),
                                onClick = {
                                    val added = container.cookieJar.addCookie(cookieUrl.trim(), cookieHeader.trim())
                                    if (added) {
                                        cookieHeader = ""
                                        onShowMessage("Cookie salvo com sucesso")
                                    } else {
                                        onShowMessage("URL ou formato de cookie inválido")
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Cookie,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Importar cookie")
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                            Text(
                                text = "Identificação do navegador (User-Agent)",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            OutlinedTextField(
                                value = userAgent,
                                onValueChange = { userAgent = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("User-Agent padrão") },
                            )
                            FilledTonalButton(
                                onClick = {
                                    container.networkPreferences.defaultUserAgent.set(userAgent.trim())
                                    onShowMessage("User-Agent salvo (reinicie ou recarregue requisições para aplicar)")
                                },
                            ) {
                                Text("Salvar User-Agent")
                            }
                        }
                    }

                    Section(SettingsSection.DANGER) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                CloudSyncDangerActions(
                                    container = container,
                                    onShowMessage = onShowMessage,
                                )
                                DangerActionRow(
                                    title = "Apagar todos os cookies",
                                    description = "Você precisará passar de novo pelas verificações dos sites.",
                                    actionLabel = "Limpar cookies",
                                    enabled = true,
                                    onAction = { showClearCookiesDialog = true },
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }

                DesktopVerticalScrollbar(
                    scrollState = scrollState,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .padding(end = 4.dp),
                )
            }
        }
    }

    if (showClearCookiesDialog) {
        AlertDialog(
            onDismissRequest = { showClearCookiesDialog = false },
            title = { Text("Apagar todos os cookies?") },
            text = { Text("Os sites que pediam verificação vão pedir de novo.") },
            confirmButton = {
                Button(
                    onClick = {
                        showClearCookiesDialog = false
                        container.cookieJar.clear()
                        onShowMessage("Todos os cookies foram limpos")
                    },
                ) {
                    Text("Limpar cookies")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCookiesDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }
}

@Composable
private fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier,
        singleLine = true,
        placeholder = { Text("Buscar ajuste") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Clear, contentDescription = "Limpar busca")
                }
            }
        } else {
            null
        },
        shape = RoundedCornerShape(12.dp),
    )
}

@Composable
internal fun SettingsStatusTile(
    label: String,
    headline: String,
    detail: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    highlightError: Boolean = false,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(start = 18.dp, top = 16.dp, end = 18.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = headline,
                style = MaterialTheme.typography.titleMedium,
                color = if (highlightError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
            TextButton(
                onClick = onAction,
                modifier = Modifier.padding(top = 2.dp),
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
internal fun DangerActionRow(
    title: String,
    description: String,
    actionLabel: String,
    enabled: Boolean,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            enabled = enabled,
            onClick = onAction,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 0.7f else 0.3f)),
        ) {
            Text(actionLabel)
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String? = null,
    content: @Composable () -> Unit,
) {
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
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun DirectoryRow(
    label: String,
    path: String,
    onOpen: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = path,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(onClick = onOpen) {
            Icon(
                imageVector = Icons.Default.FolderOpen,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("Abrir pasta")
        }
    }
}
