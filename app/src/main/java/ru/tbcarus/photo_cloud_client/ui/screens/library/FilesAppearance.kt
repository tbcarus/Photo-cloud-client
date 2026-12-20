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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.tbcarus.photo_cloud_client.media.BackupState
import ru.tbcarus.photo_cloud_client.ui.screens.files.backupTitle

internal val FilesColorScheme = ru.tbcarus.photo_cloud_client.ui.theme.CloudColorScheme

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
