package ru.tbcarus.photo_cloud_client.ui.screens.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import ru.tbcarus.photo_cloud_client.R
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.ui.components.OnResumeEffect
import ru.tbcarus.photo_cloud_client.ui.components.FileStatistic
import ru.tbcarus.photo_cloud_client.ui.components.FileStatistics

@Composable
fun FolderListScreen(viewModel: FolderBackupViewModel, onSource: (Long) -> Unit) {
    val state by viewModel.uiState.collectAsState()
    val paused by viewModel.paused.collectAsState(initial = false)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), viewModel::onFolderPicked)
    OnResumeEffect { viewModel.refreshAccess() }
    FolderListContent(state, { picker.launch(null) }, onSource, viewModel::onPickedNameChanged,
        viewModel::connect, viewModel::cancelPick, paused)
}

@Composable
fun FolderListContent(state: FolderBackupUiState, onAdd: () -> Unit, onSource: (Long) -> Unit,
                      onName: (String) -> Unit = {}, onConnect: () -> Unit = {}, onCancel: () -> Unit = {}, paused: Boolean = false) {
    LazyColumn(Modifier.fillMaxSize().testTag("folder-list"), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { ru.tbcarus.photo_cloud_client.ui.components.BackupPauseNotice(paused) }
        if (!state.loaded) item { Text("Получаем состояние…") }
        else if (state.account == null) item { Text("Войдите в аккаунт и задайте адрес сервера, чтобы подключать папки.") }
        else {
            if (state.sources.isEmpty()) item {
                Text("Нет подключённых папок", style = MaterialTheme.typography.titleMedium)
                Text("Добавьте папку телефона, чтобы автоматически сохранять новые и изменённые файлы в облаке.",
                    style = MaterialTheme.typography.bodyMedium)
            }
            items(state.sources.sortedBy { !needsFolderAttention(it, state.counters[it.id]) }, key = { it.id }) { source ->
                Surface(onClick = { onSource(source.id) }, shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().testTag("folder-${source.id}")) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(source.localName, style = MaterialTheme.typography.titleMedium)
                            Text(folderStatus(source, state.counters[source.id]), style = MaterialTheme.typography.bodyMedium,
                                color = if (needsFolderAttention(source, state.counters[source.id])) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                            source.lastScanAt?.let { Text(folderScanText(it), style = MaterialTheme.typography.bodySmall) }
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Подробности")
                    }
                }
            }
            item {
                val picked = state.picked
                if (picked == null) Button(onClick = onAdd, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Добавить папку") }
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Выбрана папка: ${picked.localName}")
                    OutlinedTextField(picked.serverName, onName, label = { Text("Имя в облаке") },
                        enabled = !state.busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onConnect, enabled = !state.busy) { Text("Подключить") }
                        TextButton(onCancel, enabled = !state.busy) { Text("Отмена") }
                    }
                }
            }
            state.message?.let { item { Text(folderProblem(it), color = MaterialTheme.colorScheme.error) } }
        }
    }
}

@Composable
fun FolderDetailScreen(viewModel: FolderBackupViewModel, sourceId: Long, onCloud: (BackupSource) -> Unit) {
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(sourceId) { viewModel.selectSource(sourceId) }
    DisposableEffect(Unit) { onDispose { viewModel.selectSource(null) } }
    val paused by viewModel.paused.collectAsState(initial = false)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { viewModel.restoreAccess(sourceId, it) }
    OnResumeEffect { viewModel.refreshAccess() }
    FolderDetailContent(state, sourceId,
        onCloud = { state.sources.find { it.id == sourceId }?.let(onCloud) },
        onRestore = { state.sources.find { it.id == sourceId }?.let { picker.launch(Uri.parse(it.treeUri)) } },
        onRetry = { viewModel.retry(sourceId, it) }, onCancel = { viewModel.cancelFailed(sourceId) },
        onDisable = { state.sources.find { it.id == sourceId }?.let(viewModel::disable) })
}

@Composable
fun FolderDetailContent(state: FolderBackupUiState, sourceId: Long, onCloud: () -> Unit = {},
                        onRestore: () -> Unit = {}, onRetry: (String?) -> Unit = {},
                        onCancel: () -> Unit = {}, onDisable: () -> Unit = {}) {
    val source = state.sources.find { it.id == sourceId }
    val summary = state.detailFiles?.takeIf { state.detailSourceId == sourceId }?.let(::folderFileSummary)
    LazyColumn(Modifier.fillMaxSize().testTag("folder-details"), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (source == null) item { Text(if (state.loaded) "Источник больше недоступен" else "Получаем состояние…") }
        else {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(localFolderPath(source), style = MaterialTheme.typography.bodyMedium)
                    Text("В облаке: AutoUploads/${source.serverName}", style = MaterialTheme.typography.bodyMedium)
                    Text(folderStatus(source, state.counters[source.id]),
                        color = if (needsFolderAttention(source, state.counters[source.id])) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                    source.lastScanAt?.let { Text(folderScanText(it), style = MaterialTheme.typography.bodySmall) }
                    if (source.serverRootFolderId != null) OutlinedButton(onCloud, enabled = !state.busy) { Text("Открыть в облаке") }
                    else Text("Папка в облаке ещё не подтверждена сервером", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (source.registrationState == RegistrationState.ACTIVE || source.registrationState == RegistrationState.REMOTE_DISABLED) item {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Файлы", style = MaterialTheme.typography.titleMedium)
                        if (summary == null) Text("Получаем статистику…") else {
                            FileStatistics(listOf(
                                FileStatistic(stringResource(R.string.stats_detected), summary.total), FileStatistic(stringResource(R.string.stats_saved), summary.saved),
                                FileStatistic(stringResource(R.string.stats_waiting), summary.waiting), FileStatistic(stringResource(R.string.stats_processing), summary.processing),
                                FileStatistic(stringResource(R.string.stats_errors), summary.errors, error = true), FileStatistic(stringResource(R.string.stats_skipped), summary.skipped)
                            ))
                            Text("По последней проверке доступных файлов.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (source.registrationState == RegistrationState.ACTIVE && source.accessState != SourceAccess.AVAILABLE) item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (source.accessState == SourceAccess.PERMISSION_LOST)
                        "Android больше не разрешает читать эту папку. Выберите её повторно."
                        else "Папка или хранилище сейчас недоступны. Подключите хранилище или выберите исходную папку повторно.")
                    Button(onRestore, enabled = !state.busy) { Text("Восстановить доступ") }
                }
            }
            source.registrationError?.let { item { Text(folderProblem(it), color = MaterialTheme.colorScheme.error) } }
            state.message?.let { item { Text(folderProblem(it), color = MaterialTheme.colorScheme.error) } }
            item {
                Column { SourceControls(source, state.busy, onRetry, onCancel, onDisable) }
            }
            if (!summary?.problems.isNullOrEmpty()) {
                item { Text("Не удалось сохранить", style = MaterialTheme.typography.titleMedium) }
                items(summary!!.problems.take(10), key = { it.id }) { file ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(file.relativePath, style = MaterialTheme.typography.bodyMedium)
                        Text(folderProblem(file.failureReason), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                if (summary.problems.size > 10) item { Text("Ещё ${fileCount(summary.problems.size - 10)} с проблемами") }
            }
        }
    }
}

private fun folderScanText(at: Long) = lastScanText(at).replace("Последнее сканирование", "Последняя проверка")
