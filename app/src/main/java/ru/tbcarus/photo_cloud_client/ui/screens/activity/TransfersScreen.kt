package ru.tbcarus.photo_cloud_client.ui.screens.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import ru.tbcarus.photo_cloud_client.transfer.*
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.library.TransferPanel
import java.text.DateFormat
import java.util.Date

@Composable
fun TransfersScreen(operations: List<TransferOperation>, onOpen: (String) -> Unit, onClear: () -> Unit) {
    var history by rememberSaveable { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (operations.isEmpty()) item { Text("Нет передач", Modifier.padding(vertical = 24.dp)) }
        ManualUploadCategory.entries.forEach { category ->
            val rows = operations.filter { it.category == category }
            if (rows.isNotEmpty()) {
                item {
                    if (category == ManualUploadCategory.FINISHED) {
                        TextButton(onClick = { history = !history }) { Text("Завершённые (${rows.size}) ${if (history) "▴" else "▾"}") }
                    } else Text(when(category) {
                        ManualUploadCategory.ATTENTION -> "Требуют внимания"
                        ManualUploadCategory.PROCESSING -> "Выполняются"
                        else -> "Ожидают"
                    }, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                }
                if (category != ManualUploadCategory.FINISHED || history) {
                    items(rows, key = { it.id }) { operation ->
                        Surface(onClick = { onOpen(operation.id) }, shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(12.dp)) {
                                Icon(when {
                                    operation.download != null -> Icons.Default.Download
                                    operation.preparation != null -> Icons.Default.Folder
                                    else -> Icons.Default.UploadFile
                                }, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(operation.title, style = MaterialTheme.typography.titleSmall)
                                    Text(operation.status, style = MaterialTheme.typography.bodySmall)
                                    if (operation.statistics.isNotEmpty()) Text(operation.statistics, style = MaterialTheme.typography.bodySmall)
                                    OperationProgress(operation)
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Подробности")
                            }
                        }
                    }
                    if (category == ManualUploadCategory.FINISHED) item {
                        TextButton(onClick = onClear) { Text("Очистить завершённые") }
                        Text("История очищается без удаления файлов и папок.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun OperationProgress(operation: TransferOperation) {
    val download = operation.download as? TransferState.Running
    when {
        download != null -> {
            val total = download.bytesTotal
            if (total != null && total > 0) {
                LinearProgressIndicator(progress = { (download.bytesDone.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text("${download.bytesDone} из $total байт", style = MaterialTheme.typography.bodySmall)
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        operation.total > 1 -> LinearProgressIndicator(progress = { operation.saved.toFloat() / operation.total }, modifier = Modifier.fillMaxWidth())
        operation.category == ManualUploadCategory.PROCESSING -> {
            val progress = operation.jobs.singleOrNull()?.byteProgress()
            if (progress != null) {
                LinearProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxWidth())
                Text("Подтверждено ${progress.confirmedBytes} из ${progress.totalBytes} байт", style = MaterialTheme.typography.bodySmall)
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun TransferDetailsScreen(id: String, viewModel: LibraryViewModel, onCloud: () -> Unit, onRemoved: () -> Unit) {
    val operations by viewModel.operations.collectAsState()
    val operation = operations.find { it.id == id }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (operation == null) { Text("Операция больше недоступна", Modifier.padding(16.dp)); return }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(if (operation.download != null) operation.title else "Загрузка файлов", style = MaterialTheme.typography.titleLarge)
            if (operation.download != null) Text("Скачивание файла")
            else if (operation.preparation != null || operation.jobs.size == 1) Text(operation.title)
            if (operation.download == null) Text("Назначение: ${operation.destination}")
            operation.createdAt?.let { Text("Начало: ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, java.util.Locale.forLanguageTag("ru")).format(Date(it))}") }
            Text(operation.status)
            if (operation.statistics.isNotEmpty()) Text(operation.statistics)
            OperationProgress(operation)
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        item {
            if (operation.canOpen) TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                message = viewModel.openTransferDestination(operation)
                if (message == null) onCloud()
            } }) { Text("Открыть в облаке") }
            if (operation.category == ManualUploadCategory.FINISHED) TextButton(onClick = {
                if (operation.download != null) viewModel.dismissTransfer() else viewModel.clearTransferOperation(operation.id)
                onRemoved()
            }) { Text("Очистить операцию") }
            operation.preparation?.let { row ->
                row.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (row.state in setOf(FolderUploadPreparation.FAILED, FolderUploadPreparation.CANCELLED)) {
                    TextButton(onClick = { viewModel.retryFolderPreparation(row.operationId) }) { Text("Повторить подготовку") }
                }
                if (row.state in setOf(FolderUploadPreparation.QUEUED, FolderUploadPreparation.PREPARING, FolderUploadPreparation.WAITING, FolderUploadPreparation.FAILED)) {
                    TextButton(onClick = { viewModel.cancelFolderPreparation(row.operationId) }) { Text("Отменить подготовку") }
                }
            }
            if (operation.download != null) TransferPanel(operation.download, viewModel::cancelTransfer, viewModel::dismissTransfer)
            if (operation.download == null) Text("Отмена не удаляет уже сохранённые файлы и созданные папки.", style = MaterialTheme.typography.bodySmall)
        }
        items(operation.jobs.sortedBy { when (it.status) {
            ManualUploadJob.FAILED -> 0
            ManualUploadJob.UNCERTAIN -> 1
            ManualUploadJob.COMPLETED, ManualUploadJob.CANCELLED -> 3
            else -> 2
        } }, key = { it.id }) { job ->
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                  Column(Modifier.weight(1f)) {
                    Text(job.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    job.relativePath?.takeIf { it != job.name }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(when (job.status) {
                        ManualUploadJob.QUEUED -> "Ожидает загрузки"
                        ManualUploadJob.VERIFYING -> "Проверка файла"
                        ManualUploadJob.RUNNING -> "В обработке"
                        ManualUploadJob.COMPLETED -> "Сохранено в облаке"
                        ManualUploadJob.FAILED -> "Ошибка: ${job.error ?: "неизвестная"}"
                        ManualUploadJob.UNCERTAIN -> "Уточняется результат сервера"
                        ManualUploadJob.CANCEL_PENDING -> "Ожидает отмены на сервере"
                        ManualUploadJob.RETRY_PENDING -> "Подготовка повторной попытки"
                        else -> "Отменён"
                    }, style = MaterialTheme.typography.bodySmall)
                    if (job.status == ManualUploadJob.RUNNING || job.status == ManualUploadJob.VERIFYING) {
                        val progress = job.byteProgress()
                        if (progress != null) {
                            LinearProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxWidth())
                            Text("Подтверждено ${progress.confirmedBytes} из ${progress.totalBytes} байт", style = MaterialTheme.typography.bodySmall)
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                  }
                  val canCancel = job.status in setOf(ManualUploadJob.QUEUED, ManualUploadJob.RUNNING,
                      ManualUploadJob.VERIFYING, ManualUploadJob.UNCERTAIN, ManualUploadJob.RETRY_PENDING, ManualUploadJob.FAILED)
                  if (canCancel || job.status == ManualUploadJob.FAILED) {
                      var menu by remember { mutableStateOf(false) }
                      Box {
                          IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Действия с файлом") }
                          DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                              if (job.status == ManualUploadJob.FAILED) {
                                  DropdownMenuItem(text = { Text("Повторить") }, onClick = { menu = false; viewModel.retryManualUpload(job.id) })
                                  DropdownMenuItem(text = { Text("Удалить запись") }, onClick = { menu = false; viewModel.dismissManualUpload(job.id) })
                              }
                              if (canCancel) DropdownMenuItem(
                                  text = { Text(if (job.status == ManualUploadJob.FAILED) "Отменить загрузку" else "Отменить передачу") },
                                  onClick = { menu = false; viewModel.cancelManualUpload(job.id) })
                          }
                      }
                  }
                }
            }
        }
    }
}
