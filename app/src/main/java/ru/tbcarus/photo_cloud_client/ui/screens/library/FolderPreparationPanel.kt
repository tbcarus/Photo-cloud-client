package ru.tbcarus.photo_cloud_client.ui.screens.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.tbcarus.photo_cloud_client.transfer.FolderUploadPreparation

@Composable
fun FolderPreparationPanel(rows: List<FolderUploadPreparation>, onCancel: (String) -> Unit, onRetry: (String) -> Unit) {
    if (rows.isEmpty()) return
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        LazyColumn(Modifier.heightIn(max = 200.dp).padding(12.dp)) {
            items(rows, key = { it.operationId }) { row ->
                Column {
                    Text(row.sourceName, style = MaterialTheme.typography.titleSmall)
                    Text(when (row.state) {
                        FolderUploadPreparation.QUEUED -> "Ожидает подготовки"
                        FolderUploadPreparation.PREPARING -> "Подготовка папки"
                        FolderUploadPreparation.WAITING -> "Ожидает повтора: ${row.error.orEmpty()}"
                        FolderUploadPreparation.FAILED -> "Ошибка подготовки: ${row.error.orEmpty()}"
                        FolderUploadPreparation.CANCELLED -> "Подготовка отменена"
                        else -> if (row.fileCount == 0) "Пустое дерево сохранено в облаке"
                            else "Подготовлено файлов: ${row.fileCount}. Состояние — в ручной очереди."
                    }, style = MaterialTheme.typography.bodySmall)
                    Row {
                        if (row.state in setOf(FolderUploadPreparation.QUEUED, FolderUploadPreparation.PREPARING,
                                FolderUploadPreparation.WAITING)) {
                            TextButton(onClick = { onCancel(row.operationId) }) { Text("Отмена") }
                        }
                        if (row.state in setOf(FolderUploadPreparation.FAILED, FolderUploadPreparation.CANCELLED)) {
                            TextButton(onClick = { onRetry(row.operationId) }) { Text("Повторить") }
                        }
                    }
                }
            }
        }
    }
}
