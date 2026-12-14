package ru.tbcarus.photo_cloud_client.ui.screens.files

import ru.tbcarus.photo_cloud_client.media.*

/** Группы одного снимка Room: каждая запись учитывается ровно один раз. */
data class CameraStatistics(val detected: Int, val saved: Int, val waiting: Int, val processing: Int, val errors: Int)

fun cameraStatistics(files: List<MediaFile>): CameraStatistics {
    val counts = files.groupingBy { it.status }.eachCount()
    fun count(vararg statuses: MediaFileStatus) = statuses.sumOf { counts[it] ?: 0 }
    return CameraStatistics(
        detected = files.size - count(MediaFileStatus.LOCAL_DELETED),
        saved = count(MediaFileStatus.SYNCED),
        waiting = count(MediaFileStatus.PENDING, MediaFileStatus.CHECKSUM_READY, MediaFileStatus.PENDING_UPLOAD),
        processing = count(MediaFileStatus.HASHING, MediaFileStatus.UPLOADING),
        errors = count(MediaFileStatus.FAILED)
    )
}

fun cameraCurrentFiles(files: List<MediaFile>): List<MediaFile> = files
    .filter { it.status != MediaFileStatus.SYNCED && it.status != MediaFileStatus.LOCAL_DELETED }
    .sortedBy { when (it.status) {
        MediaFileStatus.FAILED -> 0
        MediaFileStatus.HASHING, MediaFileStatus.UPLOADING -> 1
        else -> 2
    } }

fun cameraBackupTitle(state: FilesUiState): String {
    if (!state.cameraCheckLoaded) return "Получение состояния резервного копирования…"
    when (state.cameraCheck?.check?.state) {
        CameraCheckState.RUNNING -> return "Выполняется проверка резервных копий"
        CameraCheckState.AWAITING_DECISION -> return "Резервное копирование приостановлено до решения пользователя"
        CameraCheckState.ERROR -> return "Проверка резервных копий требует внимания"
        else -> Unit
    }
    val backup = state.backupState ?: return "Получение состояния резервного копирования…"
    return when {
        backup.phase == BackupPhase.SYNCED -> "Все обнаруженные фото и видео сохранены"
        backup.phase == BackupPhase.WAITING && backup.issues.any {
            it.kind in setOf(BackupIssueKind.SCAN_FAILED, BackupIssueKind.SERVER_UNAVAILABLE, BackupIssueKind.UPLOAD_FAILED)
        } -> "Ожидается автоматический повтор"
        backup.phase == BackupPhase.WAITING && backup.counters.preparing + backup.counters.toUpload > 0 ->
            "Ожидается обработка файлов"
        else -> backupTitle(backup)
    }
}
