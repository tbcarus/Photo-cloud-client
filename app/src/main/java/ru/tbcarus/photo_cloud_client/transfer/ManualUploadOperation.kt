package ru.tbcarus.photo_cloud_client.transfer

import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.media.SyncConfig
import ru.tbcarus.photo_cloud_client.media.UploadSizeClass

/** Порядок категорий для представления; он не меняет FIFO обработки файлов. */
enum class ManualUploadCategory { ATTENTION, PROCESSING, WAITING, FINISHED }

data class ManualUploadOperation(
    val operationId: String,
    val jobs: List<ManualUploadJob>,
    val category: ManualUploadCategory,
    val saved: Int,
    val waiting: Int,
    val processing: Int,
    val failed: Int,
    val cancelled: Int
) {
    val total: Int get() = jobs.size
    // Сохранено в облаке, включая дедупликацию. Это не доля переданных байтов.
    val savedFraction: Float get() = saved.toFloat() / total
}

/** Сохранённое состояние обработки не свидетельствует о текущей сетевой активности. */
fun manualUploadOperations(jobs: List<ManualUploadJob>, account: BackupAccount?): List<ManualUploadOperation> {
    if (account == null) return emptyList()
    return jobs.filter { it.serverUrl == account.serverUrl && it.accountId == account.accountId }
        .sortedWith(compareBy<ManualUploadJob> { it.createdAt }.thenBy { it.id })
        .groupBy { it.operationId }.map { (id, files) ->
            fun count(vararg states: String) = files.count { it.status in states }
            val saved = count(ManualUploadJob.COMPLETED)
            val cancelled = count(ManualUploadJob.CANCELLED)
            val failed = count(ManualUploadJob.FAILED)
            val waiting = count(ManualUploadJob.QUEUED, ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING)
            // UNCERTAIN ещё требует сверки; это не подтверждённая ошибка и не успех.
            val processing = count(ManualUploadJob.RUNNING, ManualUploadJob.VERIFYING, ManualUploadJob.UNCERTAIN)
            val category = when {
                failed > 0 || count(ManualUploadJob.UNCERTAIN) > 0 -> ManualUploadCategory.ATTENTION
                processing > 0 -> ManualUploadCategory.PROCESSING
                waiting > 0 -> ManualUploadCategory.WAITING
                saved + cancelled == files.size -> ManualUploadCategory.FINISHED
                else -> ManualUploadCategory.ATTENTION
            }
            ManualUploadOperation(id, files, category, saved, waiting, processing, failed, cancelled)
        }.sortedBy { it.category.ordinal }
}

data class ManualUploadByteProgress(val confirmedBytes: Long, val totalBytes: Long) {
    val fraction: Float get() = (confirmedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
}

/** Только подтверждённый offset resumable-сессии; multipart и SHA-256 не дают процента. */
fun ManualUploadJob.byteProgress(): ManualUploadByteProgress? {
    val bytes = size ?: return null
    if (status == ManualUploadJob.VERIFYING || sessionRequestId == null || SyncConfig.uploadSizeClass(bytes) != UploadSizeClass.RESUMABLE) return null
    return ManualUploadByteProgress(confirmedOffset, bytes)
}
