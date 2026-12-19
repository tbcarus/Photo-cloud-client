package ru.tbcarus.photo_cloud_client.ui.screens.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.WarningAmber
import ru.tbcarus.photo_cloud_client.media.BackupPhase
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.tbcarus.photo_cloud_client.media.BackupState
import ru.tbcarus.photo_cloud_client.ui.screens.files.backupTitle

// Локальная палитра вкладки «Файлы», не зависит от обоев и темы устройства.
internal val FilesColorScheme = lightColorScheme(
    primary = Color(0xFF3569A8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEAF2FC),
    onPrimaryContainer = Color(0xFF204D80),
    secondaryContainer = Color(0xFFE3EDFA),
    onSecondaryContainer = Color(0xFF204D80),
    background = Color(0xFFF6F8FB),
    surface = Color.White,
    surfaceVariant = Color(0xFFF0F3F7),
    onBackground = Color(0xFF202C3B),
    onSurface = Color(0xFF202C3B),
    onSurfaceVariant = Color(0xFF596779),
    outlineVariant = Color(0xFFE0E6EE)
)

@Composable
internal fun BackupSummary(state: BackupState?, onOpenActivity: () -> Unit) {
    Column {
        if (state?.userPaused == true) Box(Modifier.clickable(onClick = onOpenActivity).padding(vertical = 4.dp)) {
            ru.tbcarus.photo_cloud_client.ui.components.BackupPauseNotice(true)
        }
        val attention = state?.phase == BackupPhase.ATTENTION_REQUIRED
        Surface(shape = RoundedCornerShape(16.dp), color = if (attention) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable(onClick = onOpenActivity).testTag("backup-summary").heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp)) {
                Icon(if (attention) Icons.Default.WarningAmber else Icons.Default.CloudSync, contentDescription = null,
                    tint = if (attention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(state?.let(::backupTitle) ?: "Получаем состояние…",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Открыть Активность")
            }
        }
    }
}
