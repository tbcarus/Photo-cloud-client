package ru.tbcarus.photo_cloud_client.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesUiState
import ru.tbcarus.photo_cloud_client.ui.screens.files.cameraBackupTitle
import ru.tbcarus.photo_cloud_client.ui.screens.files.cameraCurrentFiles
import ru.tbcarus.photo_cloud_client.ui.screens.files.cameraStatistics
import ru.tbcarus.photo_cloud_client.media.CameraCheckState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import ru.tbcarus.photo_cloud_client.R
import ru.tbcarus.photo_cloud_client.media.BackupIssueKind
import ru.tbcarus.photo_cloud_client.media.BackupPhase
import ru.tbcarus.photo_cloud_client.media.FailureReason
import ru.tbcarus.photo_cloud_client.media.MediaFile
import ru.tbcarus.photo_cloud_client.media.MediaFileStatus
import ru.tbcarus.photo_cloud_client.media.hasMediaLocationPermission
import ru.tbcarus.photo_cloud_client.media.hasAnyMediaReadPermission
import ru.tbcarus.photo_cloud_client.ui.components.OnResumeEffect
import ru.tbcarus.photo_cloud_client.ui.components.FileStatistic
import ru.tbcarus.photo_cloud_client.ui.components.FileStatistics
import ru.tbcarus.photo_cloud_client.ui.screens.files.CameraCheckActions
import ru.tbcarus.photo_cloud_client.ui.screens.files.CameraCheckCard
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.files.RetryMessage
import ru.tbcarus.photo_cloud_client.ui.screens.files.backupIssueText
import ru.tbcarus.photo_cloud_client.ui.screens.files.formatBackupTime

@Composable
fun FilesScreen(viewModel: FilesViewModel, onOpenSettings: () -> Unit, onAllFiles: () -> Unit, allFiles: Boolean = false) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    // Разрешения запрашиваются только на Settings; здесь — их фактическое состояние.
    // Перечитывается при каждом возврате на экран, в том числе из Settings и настроек Android.
    var hasMediaLocation by remember { mutableStateOf(context.hasMediaLocationPermission()) }
    OnResumeEffect {
        viewModel.onMediaAccessChecked(context.hasAnyMediaReadPermission())
        hasMediaLocation = context.hasMediaLocationPermission()
    }

    // Bootstrap автосинка при входе на экран (не завязан на кнопку Scan): при полном доступе к фото
    // поднимаем observer + periodic задачи через reconcile(). Системных запросов разрешений здесь нет.
    LaunchedEffect(Unit) {
        if (viewModel.isAutoSyncConfigured() && context.hasAnyMediaReadPermission()) {
            viewModel.ensureAutoSyncStarted()
        }
    }

    CameraContent(state, hasMediaLocation, onOpenSettings, onAllFiles, viewModel::retryFailed,
        CameraCheckActions(viewModel::startCheck, viewModel::cancelCheck, viewModel::retryCheck,
            viewModel::confirmCheckUpload, viewModel::deferCheck, viewModel::dismissCheck), allFiles)
}

@Composable
fun CameraContent(
    state: FilesUiState,
    hasMediaLocation: Boolean = true,
    onOpenSettings: () -> Unit = {},
    onAllFiles: () -> Unit = {},
    onRetry: () -> Unit = {},
    checkActions: CameraCheckActions = CameraCheckActions(),
    allFiles: Boolean = false
) {
    val files = remember(state.files, allFiles) { if (allFiles) state.files else cameraCurrentFiles(state.files) }
    val statistics = remember(state.files) { cameraStatistics(state.files) }
    val listState = rememberLazyListState()
    var focusedCheck by rememberSaveable { mutableStateOf(false) }
    // При входе с предупреждения решение видно сразу; «Позже» не вызывает повторную прокрутку.
    LaunchedEffect(state.cameraCheckLoaded) {
        if (!allFiles && state.cameraCheckLoaded && !focusedCheck) {
            focusedCheck = true
            if (state.cameraCheck?.check?.state in setOf(CameraCheckState.AWAITING_DECISION, CameraCheckState.ERROR)) {
                listState.scrollToItem(2)
            }
        }
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("camera-list"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!allFiles) {
            item(key = "user-pause") { ru.tbcarus.photo_cloud_client.ui.components.BackupPauseNotice(state.backupState?.userPaused == true) }
            item(key = "state") { BackupStateCard(state) }
            item(key = "statistics") {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Статистика", style = MaterialTheme.typography.titleSmall)
                        if (!state.filesLoaded) Text("Получение статистики…") else {
                            FileStatistics(listOf(
                                FileStatistic(stringResource(R.string.stats_detected), statistics.detected), FileStatistic(stringResource(R.string.stats_saved), statistics.saved),
                                FileStatistic(stringResource(R.string.stats_waiting), statistics.waiting), FileStatistic(stringResource(R.string.stats_processing), statistics.processing),
                                FileStatistic(stringResource(R.string.stats_errors), statistics.errors, error = true)
                            ))
                        }
                        Text("Наличие копий в облаке проверяется отдельно", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item(key = "check") {
                if (state.cameraCheckLoaded) CameraCheckCard(state.cameraCheck, state.checkBusy, state.checkMessage, checkActions,
                    retryFailed = statistics.errors > 0 && (state.cameraCheck == null || state.cameraCheck.check.state == CameraCheckState.FINISHED),
                    retryingFailed = state.retryingFailed, onRetryFailed = onRetry)
                else Text("Получение состояния проверки…")
            }
        } else {
            item { Text("Локальные записи камеры и состояния резервного копирования", style = MaterialTheme.typography.bodyMedium) }
        }
        if (statistics.errors > 0 || state.retryMessage != null) {
            item { RetryFailedRow(if (!allFiles && state.cameraCheckLoaded && (state.cameraCheck == null || state.cameraCheck.check.state == CameraCheckState.FINISHED)) 0 else statistics.errors,
                state.retryingFailed, state.retryMessage, onRetry, onOpenSettings) }
        }
        if (!allFiles) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Текущие и проблемные файлы", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = onAllFiles) { Text("Все файлы") }
                }
                if (state.filesLoaded && files.isEmpty()) Text("Нет текущих и проблемных файлов", style = MaterialTheme.typography.bodySmall)
            }
        } else if (state.filesLoaded && files.isEmpty()) {
            item { Text("Локальных записей пока нет") }
        }
        items(files, key = { it.uri }) { file ->
            MediaFileListItem(file)
            HorizontalDivider()
        }
        if (!allFiles && !hasMediaLocation && state.backupState?.issues?.none { it.kind == BackupIssueKind.NO_MEDIA_PERMISSION } == true) {
            item { MediaLocationHintCard() }
        }
    }
}

/**
 * Состояние резервного копирования: фаза, все актуальные причины (проблема одной части не скрывается
 * работой другой), счётчики индекса и время последней проверки и отправки. Прогресса в процентах нет.
 */
@Composable
private fun BackupStateCard(uiState: FilesUiState) {
    val state = uiState.backupState
    val phase = when (uiState.cameraCheck?.check?.state) {
        CameraCheckState.AWAITING_DECISION, CameraCheckState.ERROR -> BackupPhase.ATTENTION_REQUIRED
        CameraCheckState.RUNNING -> BackupPhase.RUNNING
        else -> state?.phase
    }
    val container = when (phase) {
        BackupPhase.ATTENTION_REQUIRED -> MaterialTheme.colorScheme.errorContainer
        BackupPhase.SYNCED -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val onContainer = when (phase) {
        BackupPhase.ATTENTION_REQUIRED -> MaterialTheme.colorScheme.onErrorContainer
        BackupPhase.SYNCED -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val now = System.currentTimeMillis()
    val formatTime = { at: Long -> formatBackupTime(at, now) }

    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Немодальный индикатор: прогон может идти и когда нужна реакция пользователя (Поставщик без входа).
                if (state?.isRunning == true || uiState.cameraCheck?.check?.state == CameraCheckState.RUNNING) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = onContainer)
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = cameraBackupTitle(uiState),
                    style = MaterialTheme.typography.titleSmall,
                    color = onContainer
                )
            }
            state?.issues?.forEach { issue ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = backupIssueText(issue, state.counters, formatTime),
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainer
                )
            }

        }
    }
}

/** Ручной повтор всех FAILED одной кнопкой; индивидуальных повторов нет. */
@Composable
private fun RetryFailedRow(
    failed: Int,
    retrying: Boolean,
    message: RetryMessage?,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (failed > 0) {
            Button(onClick = onRetry, enabled = !retrying) {
                Text(stringResource(R.string.retry_upload))
            }
        }
        message?.let {
            Text(text = it.text, style = MaterialTheme.typography.bodySmall)
            if (it.needsSettings) {
                TextButton(onClick = onOpenSettings) { Text("Открыть настройки") }
            }
        }
    }
}

@Composable
private fun MediaLocationHintCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "Нет доступа к геоданным фото.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                text = "Резервное копирование продолжается, но координаты съёмки могут не сохраниться в копии. " +
                    "Доступ можно выдать на экране «Настройки».",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
private fun MediaFileListItem(file: MediaFile) {
    var details by rememberSaveable(file.uri) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
    ) {
        Text(
            text = file.displayName,
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = buildSecondaryLine(file),
            style = MaterialTheme.typography.bodySmall,
            color = if (file.status == MediaFileStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = { details = !details }) { Text(if (details) "Скрыть подробности" else "Подробности") }
        if (details) {
            Text("Путь: ${file.relativePath ?: "неизвестен"}", style = MaterialTheme.typography.bodySmall)
            Text("Тип: ${file.mimeType}; контрольная сумма: ${if (file.checksum != null) "вычислена" else "не вычислена"}",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun buildSecondaryLine(file: MediaFile): String {
    val size     = formatSize(file.size)
    val status   = formatStatus(file.status)
    val base = "$status · $size"
    // Для FAILED показываем краткую причину (Stage 5K).
    val reason = file.failureReason?.takeIf { file.status == MediaFileStatus.FAILED }?.let { "\n${formatFailureReason(it)}" } ?: ""
    return base + reason
}

private fun formatFailureReason(reason: FailureReason): String = when (reason) {
    FailureReason.CHECKSUM_IO    -> "Не удалось прочитать файл для вычисления контрольной суммы"
    FailureReason.FILE_NOT_FOUND -> "Файл не найден"
    FailureReason.PERMISSION     -> "Нет доступа к файлу"
    FailureReason.NOT_IMAGE      -> "Неподдерживаемый файл"
    FailureReason.SIZE_UNKNOWN   -> "Размер файла неизвестен"
    FailureReason.FILE_TOO_LARGE -> "Файл больше 20 GiB"
    FailureReason.HTTP_400       -> "HTTP 400"
    FailureReason.HTTP_409       -> "HTTP 409"
    FailureReason.HTTP_413       -> "HTTP 413"
    FailureReason.CHANGED_DURING_UPLOAD -> "Содержимое файла изменяется во время загрузки"
    FailureReason.UNKNOWN        -> "Неизвестная ошибка"
    FailureReason.PUBLICATION_UNKNOWN -> "Результат загрузки неизвестен"
    FailureReason.PUBLICATION_CONFLICT -> "Конфликт содержимого в назначении"
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1_024     -> "%.0f KB".format(bytes / 1_024.0)
    else               -> "$bytes B"
}

private fun formatStatus(status: MediaFileStatus): String = when (status) {
    MediaFileStatus.PENDING        -> "Ожидает подготовки"
    MediaFileStatus.HASHING        -> "Вычисление контрольной суммы"
    MediaFileStatus.CHECKSUM_READY -> "Ожидает сверки с сервером"
    MediaFileStatus.PENDING_UPLOAD -> "Ожидает загрузки"
    MediaFileStatus.UPLOADING      -> "Загрузка"
    MediaFileStatus.SYNCED         -> "Сохранён"
    MediaFileStatus.FAILED         -> "Ошибка"
    MediaFileStatus.LOCAL_DELETED  -> "Удалён локально"
}
