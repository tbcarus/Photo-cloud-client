package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/** Подтверждение отключения автоматического источника: одно для Settings и Library. */
@Composable
fun DisableSourceDialog(folderName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Отключить резервное копирование?") },
        text = {
            Text(
                "Папка «$folderName» больше не будет копироваться. Файлы на телефоне и в облаке сохранятся."
            )
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onConfirm()
            }) { Text("Отключить", color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}
