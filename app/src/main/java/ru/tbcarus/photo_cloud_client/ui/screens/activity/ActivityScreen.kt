package ru.tbcarus.photo_cloud_client.ui.screens.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.SyncAlt
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import ru.tbcarus.photo_cloud_client.R
import ru.tbcarus.photo_cloud_client.media.hasAnyMediaReadPermission
import ru.tbcarus.photo_cloud_client.ui.components.OnResumeEffect
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupViewModel

@Composable
fun ActivityScreen(camera: FilesViewModel, folders: FolderBackupViewModel, library: LibraryViewModel,
                   onCamera: () -> Unit, onFolders: () -> Unit, onTransfers: () -> Unit) {
    val cameraState by camera.uiState.collectAsState()
    val folderState by folders.uiState.collectAsState()
    val operations by library.operations.collectAsState()
    val context = LocalContext.current
    OnResumeEffect {
        camera.onMediaAccessChecked(context.hasAnyMediaReadPermission())
        folders.refreshAccess()
    }
    LaunchedEffect(Unit) {
        if (camera.isAutoSyncConfigured() && context.hasAnyMediaReadPermission()) camera.ensureAutoSyncStarted()
    }
    ActivityContent(cameraSummary(cameraState), foldersSummary(folderState), transfersSummary(operations),
        onCamera, onFolders, onTransfers, cameraState.backupState?.userPaused == true)
}

@Composable
fun ActivityContent(camera: ActivitySummary, folders: ActivitySummary, transfers: ActivitySummary,
                    onCamera: () -> Unit, onFolders: () -> Unit, onTransfers: () -> Unit, paused: Boolean = false) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ru.tbcarus.photo_cloud_client.ui.components.BackupPauseNotice(paused)
        ActivityRow("Камера", Icons.Default.CameraAlt, camera, onCamera)
        ActivityRow(stringResource(R.string.connected_folders), Icons.Default.Folder, folders, onFolders)
        ActivityRow("Передачи", Icons.Default.SyncAlt, transfers, onTransfers)
    }
}

@Composable
private fun ActivityRow(title: String, icon: ImageVector, summary: ActivitySummary, onClick: () -> Unit) {
    val attention = summary.warning != null
    Surface(onClick = onClick, shape = MaterialTheme.shapes.medium,
        color = if (attention) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().testTag("activity-$title")) {
        Row(Modifier.heightIn(min = 80.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (attention) Icons.Default.WarningAmber else icon, null,
                tint = if (attention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text((if (summary.transferAttention > 0) stringResource(transferAttentionResource(summary.transferAttention), summary.transferAttention)
                    else summary.warning?.let(::activityWarningText) ?: summary.text).replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium,
                    color = if (attention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun activityWarningText(warning: String): String = warning
    .removePrefix("Камера на паузе: ")
    .removePrefix("Камера: ")
    .removePrefix("Папки: ")
    .removePrefix("Передачи ")

private fun transferAttentionResource(count: Int): Int = when {
    count % 10 == 1 && count % 100 != 11 -> R.string.transfers_attention_one
    count % 10 in 2..4 && count % 100 !in 12..14 -> R.string.transfers_attention_few
    else -> R.string.transfers_attention_many
}
