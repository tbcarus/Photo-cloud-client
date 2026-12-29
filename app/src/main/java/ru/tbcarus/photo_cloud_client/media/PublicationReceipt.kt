package ru.tbcarus.photo_cloud_client.media

import androidx.room.withTransaction
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.transfer.*
import javax.inject.Inject

/** Та же фиксация квитанции для complete, GET и read-only сверки назначения. */
class PublicationReceipt @Inject constructor(
    private val db: AppDatabase,
    private val saf: SafUploadSource,
    private val accounts: BackupAccountProvider,
    private val cameraScheduler: SyncScheduler,
    private val safScheduler: FolderBackupScheduler,
    private val manualScheduler: ManualUploadScheduler,
    private val pause: AutomaticBackupPause,
    private val network: AutomaticBackupNetwork,
    private val status: SyncStatusStore
) {
    suspend fun complete(record: UploadSessionRecord, file: FileItemDto): Boolean {
        if ((file.id ?: 0) <= 0 || !file.checksum.equals(record.checksum, ignoreCase = true)) return false
        if (accounts.current() != BackupAccount(record.serverUrl, record.accountId)) return false
        if (record.sourceKind == "SAF") return saf.published(record, file)
        return db.withTransaction {
            val saved = db.uploadSessionDao().get(record.clientRequestId) ?: return@withTransaction true
            if (saved.copy(nextPollAt = record.nextPollAt, finalizingStartedAt = record.finalizingStartedAt,
                    cancelPending = record.cancelPending) != record) return@withTransaction false
            when (record.sourceKind) {
                "MANUAL" -> {
                    val job = db.manualUploadDao().get(record.sourceId)
                    if (job == null || job.sessionRequestId != record.clientRequestId) {
                        db.uploadSessionDao().delete(record.clientRequestId)
                        return@withTransaction true
                    }
                    if (job.uri != record.uri ||
                        job.size != record.size || (job.lastModified ?: 0) != record.lastModified ||
                        job.folderId != record.folderId || job.name != record.originalFilename ||
                        !job.checksum.equals(record.checksum, ignoreCase = true)) return@withTransaction false
                    db.manualUploadDao().finishSession(job.id, record.clientRequestId, true)
                }
                "CAMERA" -> {
                    val dao = db.mediaFileDao()
                    val local = dao.getByUri(record.sourceId)
                    if (local != null && local.uri == record.uri && local.size == record.size &&
                        local.lastModified == record.lastModified && local.collection == record.collection &&
                        local.displayName.ifBlank { "file_${local.mediaStoreId}" } == record.originalFilename &&
                        local.checksum.equals(record.checksum, ignoreCase = true) &&
                        local.status in setOf(MediaFileStatus.PENDING_UPLOAD, MediaFileStatus.UPLOADING)) {
                        dao.acceptCameraReceipt(local, file.id!!)
                    }
                    // Старая версия не завершает новую строку Camera.
                    db.uploadSessionDao().delete(record.clientRequestId)
                    true
                }
                else -> false
            }
        }
    }

    suspend fun wake(record: UploadSessionRecord, completed: Boolean) {
        try {
            if (accounts.current() != BackupAccount(record.serverUrl, record.accountId)) return
            if (record.sourceKind == "CAMERA" && completed) status.recordUploaderRun(null, true)
            if (record.sourceKind == "MANUAL") manualScheduler.continueRun(0)
            else if (!pause.isPaused() && network.current() != null) {
                if (record.sourceKind == "SAF") safScheduler.deferRun(0) else cameraScheduler.signalUpload()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Итог уже зафиксирован; следующий запуск исходной очереди подхватит её остаток.
            android.util.Log.e("PublicationReceipt", "Не удалось разбудить исходную очередь", e)
        }
    }

    /** Безопасная остановка неоднозначной публикации; UUID остаётся для следующей read-only сверки. */
    suspend fun unresolved(record: UploadSessionRecord, detail: String) = db.withTransaction {
        if (db.uploadSessionDao().get(record.clientRequestId) == null) return@withTransaction
        db.uploadSessionDao().deferPoll(record.clientRequestId, -1)
        when (record.sourceKind) {
            "MANUAL" -> {
                val job = db.manualUploadDao().get(record.sourceId)
                if (job?.sessionRequestId == record.clientRequestId)
                    db.manualUploadDao().setStatus(job.id, job.status, detail)
            }
            "SAF" -> {
                val file = record.sourceId.toLongOrNull()?.let { db.backupTreeDao().file(it) }
                val source = file?.let { db.backupSourceDao().get(it.sourceId) }
                if (file != null && source != null && source.sourceUuid == record.backupSource &&
                    source.serverUrl == record.serverUrl && source.accountId == record.accountId &&
                    file.name == record.originalFilename && file.size == record.size &&
                    (file.lastModified ?: 0) == record.lastModified && file.checksum == record.checksum)
                    db.backupTreeDao().updateFile(file.copy(status = BackupFileStatus.CONFLICT, failureReason = detail))
            }
            "CAMERA" -> Unit // Ожидающая голова остаётся в FIFO; повторная передача запрещена.
        }
    }
}

/** Вызывается внутри транзакции публикации; прежний путь complete использует ту же условную запись. */
internal suspend fun MediaFileDao.acceptCameraReceipt(file: MediaFile, serverId: Long): Int {
    if (file.status == MediaFileStatus.PENDING_UPLOAD)
        updateStatusIfUnchanged(file, MediaFileStatus.PENDING_UPLOAD, MediaFileStatus.UPLOADING)
    return markUploadedIfUnchanged(file.uri, serverId, file.checksum, file.size, file.lastModified)
}
