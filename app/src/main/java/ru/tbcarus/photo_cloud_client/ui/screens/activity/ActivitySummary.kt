package ru.tbcarus.photo_cloud_client.ui.screens.activity

import ru.tbcarus.photo_cloud_client.backup.RegistrationState
import ru.tbcarus.photo_cloud_client.backup.SourceAccess
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadJob
import ru.tbcarus.photo_cloud_client.transfer.TransferState
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesUiState
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupUiState

data class ActivitySummary(val text: String, val warning: String? = null)

fun cameraSummary(state: FilesUiState): ActivitySummary {
    val check = state.cameraCheck?.check
    val pause = when (check?.state) {
        CameraCheckState.AWAITING_DECISION -> "Камера на паузе: требуется решение по проверке копий"
        CameraCheckState.ERROR -> when (check.error) {
            CameraCheckError.NO_MEDIA_PERMISSION, CameraCheckError.NOT_SIGNED_IN,
            CameraCheckError.NO_SERVER_ADDRESS, CameraCheckError.AUTH,
            CameraCheckError.DESTINATION_CHANGED -> "Камера на паузе: проверка копий требует внимания"
            else -> null
        }
        else -> null
    }
    val backup = state.backupState
    val issue = backup?.issues?.firstOrNull { it.kind in setOf(
        BackupIssueKind.NO_MEDIA_PERMISSION, BackupIssueKind.NOT_SIGNED_IN,
        BackupIssueKind.NO_SERVER_ADDRESS, BackupIssueKind.FILES_FAILED
    ) }?.kind
    val warning = pause ?: when (issue) {
        BackupIssueKind.NO_MEDIA_PERMISSION -> "Камера: предоставьте доступ к фото и видео"
        BackupIssueKind.NOT_SIGNED_IN -> "Камера: требуется вход в аккаунт"
        BackupIssueKind.NO_SERVER_ADDRESS -> "Камера: укажите адрес сервера"
        BackupIssueKind.FILES_FAILED -> "Камера: ошибки загрузки — ${backup!!.counters.failed}"
        else -> null
    }
    val text = when {
        pause != null -> "Резервирование на паузе до вашего решения"
        check?.state == CameraCheckState.RUNNING -> "Выполняется проверка резервных копий"
        check?.state == CameraCheckState.ERROR -> "Проверка ожидает повтора; загрузки камеры на паузе"
        warning != null -> warning.removePrefix("Камера: ")
        backup == null || !state.cameraCheckLoaded -> "Получаем состояние…"
        backup.isRunning -> "Выполняется резервное копирование"
        backup.issues.any { it.kind in setOf(BackupIssueKind.SCAN_FAILED,
            BackupIssueKind.UPLOAD_FAILED, BackupIssueKind.SERVER_UNAVAILABLE) } -> "Ожидание автоматического повтора"
        backup.counters.preparing + backup.counters.toUpload > 0 ->
            "Ожидают обработки и загрузки: ${backup.counters.preparing + backup.counters.toUpload}"
        backup.phase == BackupPhase.SYNCED -> "Все обнаруженные фото и видео сохранены"
        else -> "Ожидание проверки фото и видео"
    }
    return ActivitySummary(text, warning)
}

fun foldersSummary(state: FolderBackupUiState): ActivitySummary {
    if (!state.loaded) return ActivitySummary("Получаем состояние…")
    if (state.account == null) return ActivitySummary("Требуется вход и адрес сервера")
    val active = state.sources.filter { it.registrationState == RegistrationState.ACTIVE }
    val warning = when {
        active.any { it.accessState == SourceAccess.PERMISSION_LOST } -> "Папки: требуется восстановить доступ"
        state.sources.any { it.registrationState == RegistrationState.REGISTRATION_FAILED } -> "Папки: не удалось подключить источник"
        active.any { (state.counters[it.id]?.failed ?: 0) > 0 } -> "Папки: есть ошибки загрузки"
        else -> null
    }
    return ActivitySummary(when {
        warning != null -> warning.removePrefix("Папки: ")
        active.any { it.accessState == SourceAccess.UNAVAILABLE } -> "Ожидание доступа к папке"
        state.sources.any { it.registrationState == RegistrationState.PENDING_REGISTRATION } -> "Ожидание подключения папки"
        active.isNotEmpty() -> "Подключено папок: ${active.size}"
        state.sources.isNotEmpty() -> "Резервирование папок отключено"
        else -> "Нет подключённых папок"
    }, warning)
}

fun transfersSummary(jobs: List<ManualUploadJob>, transfer: TransferState): ActivitySummary {
    val running = jobs.count { it.status in setOf(ManualUploadJob.RUNNING, ManualUploadJob.VERIFYING) } +
        if (transfer is TransferState.Running) 1 else 0
    val waiting = jobs.count { it.status in setOf(ManualUploadJob.QUEUED, ManualUploadJob.UNCERTAIN,
        ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING) }
    val failed = jobs.count { it.status == ManualUploadJob.FAILED }
    val warning = when {
        failed > 0 -> "Передачи: ошибок загрузки — $failed"
        transfer is TransferState.AwaitingDestination -> "Передачи: выберите место сохранения"
        transfer is TransferState.Finished && (transfer.issues.isNotEmpty() || (!transfer.cancelled && transfer.stopReason != null)) ->
            "Передачи: есть незавершённые файлы — откройте результат"
        else -> null
    }
    val text = buildList {
        if (running + waiting > 0) add("Выполняется: $running, ожидают: $waiting")
        if (warning != null) add(warning.removePrefix("Передачи: "))
    }.joinToString(" · ").ifEmpty { "Нет текущих передач" }
    return ActivitySummary(text, warning)
}
