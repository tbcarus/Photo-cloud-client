package ru.tbcarus.photo_cloud_client.transfer

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** Очередь ручных файлов; серверная сессия большого файла хранится в upload_sessions по тому же UUID. */
@Entity(tableName = "manual_upload_jobs", indices = [Index(value = ["serverUrl", "accountId", "status", "createdAt"]),
    Index(value = ["serverUrl", "accountId", "operationId"])])
data class ManualUploadJob(
    @PrimaryKey val id: String,
    val serverUrl: String,
    val accountId: String,
    val uri: String,
    val name: String,
    val size: Long?,
    val mimeType: String?,
    val lastModified: Long?,
    val folderId: Long,
    val isRoot: Boolean,
    val checksum: String? = null,
    val sessionRequestId: String? = null,
    val confirmedOffset: Long = 0,
    val status: String = QUEUED,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val operationId: String,
    val destinationName: String? = null,
    val destinationPath: List<Long> = emptyList(),
    val relativePath: String? = null
) {
    companion object {
        const val QUEUED = "QUEUED"
        const val RUNNING = "RUNNING"
        const val VERIFYING = "VERIFYING"
        const val COMPLETED = "COMPLETED"
        const val FAILED = "FAILED"
        const val CANCEL_PENDING = "CANCEL_PENDING"
        const val CANCELLED = "CANCELLED"
        const val UNCERTAIN = "UNCERTAIN"
        const val RETRY_PENDING = "RETRY_PENDING"
    }
}

@Dao
interface ManualUploadDao {
    @Query("SELECT * FROM manual_upload_jobs WHERE sessionRequestId = :requestId LIMIT 1")
    suspend fun bySession(requestId: String): ManualUploadJob?

    @Query("DELETE FROM upload_sessions WHERE clientRequestId = :requestId")
    suspend fun deleteSession(requestId: String)

    @Query("UPDATE manual_upload_jobs SET status = 'COMPLETED', confirmedOffset = size, error = NULL WHERE id = :id AND sessionRequestId = :requestId AND status != 'CANCELLED' AND size IS NOT NULL")
    suspend fun completeSessionJob(id: String, requestId: String): Int

    /** Квитанция и удаление протокола фиксируются вместе; повтор не меняет терминальный итог. */
    @Transaction
    suspend fun finishSession(id: String, requestId: String, completed: Boolean): Boolean {
        val job = get(id) ?: run { deleteSession(requestId); return true }
        if (job.sessionRequestId != requestId) return false
        if (job.status == ManualUploadJob.CANCELLED && completed) return false
        if (job.status == ManualUploadJob.COMPLETED && !completed) return false
        if (completed) {
            if (completeSessionJob(id, requestId) == 0) return false
        } else if (job.status !in setOf(ManualUploadJob.RETRY_PENDING, ManualUploadJob.FAILED))
            setStatus(id, ManualUploadJob.CANCELLED)
        deleteSession(requestId)
        return true
    }

    /** UUID следующего create записывается атомарно с удалением подтверждённо истёкшей сессии. */
    @Transaction
    suspend fun restartExpired(id: String, requestId: String, nextId: String): Boolean {
        val job = get(id) ?: return false
        if (job.sessionRequestId != requestId || job.status != ManualUploadJob.RUNNING) return false
        if (setSessionRequestId(id, nextId) == 0) return false
        deleteSession(requestId)
        return true
    }

    @Query("SELECT uri FROM manual_upload_jobs")
    suspend fun allUris(): List<String>

    @Insert
    suspend fun insert(jobs: List<ManualUploadJob>)

    @Query("SELECT * FROM manual_upload_jobs ORDER BY createdAt, id")
    fun observeAll(): Flow<List<ManualUploadJob>>

    /** Ожидание пропускается; более позднее задание того же назначения не обгоняет его. */
    @Query("""
        SELECT * FROM manual_upload_jobs j WHERE serverUrl = :serverUrl AND accountId = :accountId
          AND status IN ('QUEUED','RUNNING','VERIFYING','UNCERTAIN','CANCEL_PENDING','RETRY_PENDING')
          AND NOT EXISTS (SELECT 1 FROM upload_sessions s WHERE s.clientRequestId = j.sessionRequestId
              AND s.nextPollAt != ${ru.tbcarus.photo_cloud_client.media.PublicationState.TRANSFERRING})
          AND NOT EXISTS (SELECT 1 FROM manual_upload_jobs prior JOIN upload_sessions s
              ON s.clientRequestId = prior.sessionRequestId
              WHERE prior.serverUrl = j.serverUrl AND prior.accountId = j.accountId
                AND prior.folderId = j.folderId AND LOWER(prior.name) = LOWER(j.name)
                AND (prior.createdAt < j.createdAt OR (prior.createdAt = j.createdAt AND prior.id < j.id))
                AND s.nextPollAt != ${ru.tbcarus.photo_cloud_client.media.PublicationState.TRANSFERRING})
        ORDER BY createdAt, id LIMIT 1
    """)
    suspend fun next(serverUrl: String, accountId: String): ManualUploadJob?

    @Query("SELECT * FROM manual_upload_jobs WHERE id = :id")
    suspend fun get(id: String): ManualUploadJob?

    @Query("SELECT MAX(createdAt) FROM manual_upload_jobs")
    suspend fun latestCreatedAt(): Long?

    @Query("SELECT COUNT(*) FROM manual_upload_jobs WHERE uri = :uri")
    suspend fun countUri(uri: String): Int

    @Query("DELETE FROM manual_upload_jobs WHERE id = :id AND status IN ('COMPLETED','FAILED','CANCELLED')")
    suspend fun dismiss(id: String): Int

    @Transaction
    suspend fun dismissFailed(id: String): Int {
        if (get(id)?.status != ManualUploadJob.FAILED) return 0
        return dismiss(id)
    }

    @Query("SELECT * FROM manual_upload_jobs WHERE serverUrl = :serverUrl AND accountId = :accountId AND operationId = :operationId ORDER BY createdAt, id")
    suspend fun operation(serverUrl: String, accountId: String, operationId: String): List<ManualUploadJob>

    @Query("SELECT DISTINCT operationId FROM manual_upload_jobs WHERE serverUrl = :serverUrl AND accountId = :accountId")
    suspend fun operationIds(serverUrl: String, accountId: String): List<String>

    /** Проверка всей группы и удаление выполняются атомарно, включая полностью отменённые операции. */
    @Transaction
    suspend fun dismissCompletedOperation(serverUrl: String, accountId: String, operationId: String): List<ManualUploadJob> {
        val jobs = operation(serverUrl, accountId, operationId)
        if (jobs.isEmpty() || jobs.any { it.status !in setOf(ManualUploadJob.COMPLETED, ManualUploadJob.CANCELLED) }) return emptyList()
        jobs.forEach { dismiss(it.id) }
        return jobs
    }

    @Query("UPDATE manual_upload_jobs SET status = :status, error = :error WHERE id = :id AND status NOT IN ('COMPLETED','CANCELLED')")
    suspend fun setStatus(id: String, status: String, error: String? = null): Int

    @Query("UPDATE manual_upload_jobs SET status = 'VERIFYING' WHERE id = :id AND status IN ('QUEUED','RUNNING','VERIFYING')")
    suspend fun markVerifying(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'RUNNING' WHERE id = :id AND status = 'QUEUED'")
    suspend fun markRunning(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'QUEUED' WHERE id = :id AND status = 'VERIFYING'")
    suspend fun resetVerifying(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'QUEUED' WHERE id = :id AND status IN ('RUNNING','UNCERTAIN')")
    suspend fun resetForRetry(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'UNCERTAIN' WHERE id = :id AND status = 'RUNNING'")
    suspend fun markUncertain(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'FAILED', error = :reason WHERE id = :id AND status NOT IN ('CANCEL_PENDING','COMPLETED','CANCELLED')")
    suspend fun failIfActive(id: String, reason: String): Int

    @Query("UPDATE manual_upload_jobs SET checksum = :checksum, status = 'QUEUED' WHERE id = :id AND status = 'VERIFYING'")
    suspend fun setChecksum(id: String, checksum: String): Int

    @Query("UPDATE manual_upload_jobs SET sessionRequestId = :requestId, confirmedOffset = 0 WHERE id = :id AND status = 'RUNNING'")
    suspend fun setSessionRequestId(id: String, requestId: String): Int

    @Query("UPDATE manual_upload_jobs SET sessionRequestId = NULL, confirmedOffset = 0 WHERE id = :id AND status = 'RUNNING'")
    suspend fun clearSessionRequestId(id: String): Int

    @Query("UPDATE manual_upload_jobs SET confirmedOffset = :offset WHERE id = :id AND status IN ('RUNNING','CANCEL_PENDING')")
    suspend fun setOffset(id: String, offset: Long)

    @Query("UPDATE manual_upload_jobs SET status = 'CANCEL_PENDING' WHERE id = :id AND status IN ('QUEUED','RUNNING','VERIFYING','UNCERTAIN','FAILED','RETRY_PENDING')")
    suspend fun requestCancel(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'CANCELLED' WHERE id = :id AND sessionRequestId IS NULL AND status IN ('QUEUED','VERIFYING','FAILED')")
    suspend fun cancelUnstarted(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'RETRY_PENDING', error = NULL WHERE id = :id AND status = 'FAILED'")
    suspend fun retry(id: String): Int

    @Query("UPDATE manual_upload_jobs SET status = 'QUEUED', name = :name, size = :size, mimeType = :mimeType, lastModified = :lastModified, checksum = NULL, sessionRequestId = NULL, confirmedOffset = 0, error = NULL WHERE id = :id AND status = 'RETRY_PENDING'")
    suspend fun retryReady(id: String, name: String, size: Long?, mimeType: String?, lastModified: Long?): Int
}
