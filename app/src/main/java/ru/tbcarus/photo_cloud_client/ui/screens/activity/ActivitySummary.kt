package ru.tbcarus.photo_cloud_client.ui.screens.activity

import ru.tbcarus.photo_cloud_client.backup.RegistrationState
import ru.tbcarus.photo_cloud_client.backup.SourceAccess
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadJob
import ru.tbcarus.photo_cloud_client.transfer.TransferState
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesUiState
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupUiState

data class ActivitySummary(val text: String, val warning: String? = null, val transferAttention: Int = 0)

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

/** Для вызывающих кода с уже отфильтрованными по аккаунту файловыми заданиями. */
fun transfersSummary(jobs: List<ManualUploadJob>, transfer: TransferState): ActivitySummary {
    val owner = jobs.firstOrNull()?.let { ru.tbcarus.photo_cloud_client.backup.BackupAccount(it.serverUrl, it.accountId) }
        ?: ru.tbcarus.photo_cloud_client.backup.BackupAccount("", "")
    return transfersSummary(ru.tbcarus.photo_cloud_client.transfer.transferOperations(jobs, emptyList(), transfer, owner))
}

fun transfersSummary(operations: List<ru.tbcarus.photo_cloud_client.transfer.TransferOperation>): ActivitySummary {
    val text = ru.tbcarus.photo_cloud_client.transfer.transferIndicator(operations)
    val attention = operations.count { it.category == ru.tbcarus.photo_cloud_client.transfer.ManualUploadCategory.ATTENTION }
    return ActivitySummary(text.ifEmpty { "Нет текущих передач" },
        if (attention > 0) "Требуют внимания: $attention" else null, attention)
}
