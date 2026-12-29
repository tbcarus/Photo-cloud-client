package ru.tbcarus.photo_cloud_client.backup

import android.net.Uri
import androidx.room.withTransaction
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.media.CameraSourceState
import ru.tbcarus.photo_cloud_client.media.UploadSessionRecord
import ru.tbcarus.photo_cloud_client.media.UploadByteSource
import ru.tbcarus.photo_cloud_client.transfer.LocalDocuments
import java.io.InputStream
import javax.inject.Inject

/** Проверяет именно сохранённую версию SAF-файла перед каждым блоком. Неудача stat не означает удаление. */
class SafUploadSource @Inject constructor(
    private val sources: BackupSourceDao,
    private val tree: BackupTreeDao,
    private val documents: LocalDocuments,
    private val access: SourceAccessChecker,
    private val db: AppDatabase
) : UploadByteSource {
    companion object {
        const val PUBLICATION_CONFLICT = "Не удалось связать опубликованную SAF-версию с исходным файлом; upload-сессия сохранена"
    }

    suspend fun publicationBlocked(record: UploadSessionRecord): Boolean {
        val file = record.sourceId.toLongOrNull()?.let { tree.file(it) }
        return if (file != null) file.status == BackupFileStatus.CONFLICT && file.failureReason == PUBLICATION_CONFLICT
        else sources.list(record.serverUrl, record.accountId).any {
            it.sourceUuid == record.backupSource && it.registrationError == PUBLICATION_CONFLICT
        }
    }

    /** Квитанция относится к неизменной версии сессии, а не к текущим байтам SAF. */
    suspend fun published(record: UploadSessionRecord, result: FileItemDto): Boolean {
        // stat не открывает байты и выполняется вне транзакции. Недоступность не мешает закрепить квитанцию.
        val snapshot = record.sourceId.toLongOrNull()?.let { tree.file(it) }
        val owner = snapshot?.let { sources.get(it.sourceId) }
        val metadata = try {
            if (snapshot != null && owner != null) documents.stat(Uri.parse(owner.treeUri), snapshot.documentId) else null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        return db.withTransaction {
            // Повтор после commit не должен заново привязывать уже архивированную версию.
            val saved = db.uploadSessionDao().get(record.clientRequestId) ?: return@withTransaction true
            if (saved.copy(nextPollAt = record.nextPollAt, finalizingStartedAt = record.finalizingStartedAt,
                    cancelPending = record.cancelPending) != record) return@withTransaction false
            val file = record.sourceId.toLongOrNull()?.let { tree.file(it) }
            val source = file?.let { sources.get(it.sourceId) }
            val belongs = file != null && source != null &&
                source.serverUrl == record.serverUrl && source.accountId == record.accountId &&
                source.sourceUuid == record.backupSource && file.name == record.originalFilename &&
                tree.folder(file.folderId)?.serverFolderId == record.folderId &&
                documents.documentUri(Uri.parse(source.treeUri), file.documentId).toString() == record.uri
            val valid = (result.id ?: 0) > 0 && result.folderId == record.folderId &&
                result.originalFilename == record.originalFilename && result.size == record.size &&
                result.checksum?.lowercase() == record.checksum && result.deletedAt == null
            val alreadyLinked = file?.serverFileId == result.id && file?.syncedChecksum == record.checksum
            val alreadyArchived = file?.archiveFileId == result.id && file?.archiveChecksum == record.checksum
            if (!belongs || !valid || (file!!.serverFileId != null && !alreadyLinked && !alreadyArchived)) {
                if (file != null) tree.updateFile(file.copy(status = BackupFileStatus.CONFLICT,
                    failureReason = PUBLICATION_CONFLICT, lastFailureAt = System.currentTimeMillis()))
                else sources.publicationError(record.serverUrl, record.accountId, record.backupSource, PUBLICATION_CONFLICT)
                return@withTransaction false
            }
            if (!alreadyArchived && (!alreadyLinked || file.status == BackupFileStatus.SYNCED)) {
                val stable = file == snapshot && file.size == record.size &&
                    (file.lastModified ?: 0) == record.lastModified && file.checksum == record.checksum &&
                    metadata != null && metadata.size == record.size && (metadata.lastModified ?: 0) == record.lastModified
                tree.updateFile(file.copy(serverFileId = result.id, syncedChecksum = record.checksum,
                    status = if (stable) BackupFileStatus.SYNCED else BackupFileStatus.PENDING, failureReason = null,
                    archiveName = null, archiveFileId = null, archiveChecksum = null))
            }
            db.uploadSessionDao().delete(record.clientRequestId)
            true
        }
    }

    override suspend fun currentState(record: UploadSessionRecord): CameraSourceState {
        val fileId = record.sourceId.toLongOrNull() ?: return CameraSourceState.Changed
        val file = tree.file(fileId) ?: return CameraSourceState.Missing
        val source = sources.get(file.sourceId) ?: return CameraSourceState.Missing
        if (source.serverUrl != record.serverUrl || source.accountId != record.accountId ||
            source.sourceUuid != record.backupSource || source.registrationState != RegistrationState.ACTIVE) {
            return CameraSourceState.Changed
        }
        val treeUri = Uri.parse(source.treeUri)
        if (access.check(treeUri) != SourceAccess.AVAILABLE) return CameraSourceState.Unavailable
        if (file.missingSince != null) return CameraSourceState.Missing
        if (file.status == BackupFileStatus.SYNCED) return CameraSourceState.Changed
        if (file.size == null || (file.lastModified == null && record.lastModified != 0L))
            return CameraSourceState.Unavailable
        if (file.checksum?.lowercase() != record.checksum || file.size != record.size ||
            (file.lastModified ?: 0L) != record.lastModified || file.name != record.originalFilename ||
            tree.folder(file.folderId)?.serverFolderId != record.folderId ||
            documents.documentUri(treeUri, file.documentId).toString() != record.uri) {
            return CameraSourceState.Changed
        }
        val current = documents.stat(treeUri, file.documentId) ?: return CameraSourceState.Unavailable
        if (current.isVirtual) return CameraSourceState.Unavailable
        if (current.size == null || (current.lastModified == null && record.lastModified != 0L))
            return CameraSourceState.Unavailable
        return if (current.size == record.size && (current.lastModified ?: 0L) == record.lastModified)
            CameraSourceState.Current else CameraSourceState.Changed
    }

    override fun open(record: UploadSessionRecord, offset: Long): InputStream =
        documents.openAt(Uri.parse(record.uri), offset)
}
