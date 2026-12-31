package ru.tbcarus.photo_cloud_client.transfer

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** Постоянная подготовка дерева; COMPLETED — файлы уже атомарно переданы ручной очереди. */
@Entity(tableName = "folder_upload_preparations", indices = [Index(value = ["serverUrl", "accountId", "createdAt"])])
data class FolderUploadPreparation(
    @PrimaryKey val operationId: String,
    val serverUrl: String,
    val accountId: String,
    val treeUri: String,
    val sourceName: String,
    val folderId: Long,
    val isRoot: Boolean,
    val destinationName: String?,
    val destinationPath: List<Long>,
    val state: String = QUEUED,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    // Отличает пустое дерево от операции с переданными файлами, в том числе после очистки очереди.
    val fileCount: Int = 0,
    val uploadedRootPath: List<Long> = emptyList()
) {
    companion object {
        const val QUEUED = "QUEUED"
        const val PREPARING = "PREPARING"
        const val WAITING = "WAITING"
        const val FAILED = "FAILED"
        const val COMPLETED = "COMPLETED"
        const val CANCELLED = "CANCELLED"
    }
}

@Dao
abstract class FolderUploadDao {
    @Query("SELECT * FROM folder_upload_entries WHERE operationId = :id ORDER BY ordinal, documentId")
    abstract suspend fun entries(id: String): List<FolderUploadEntry>

    @Query("SELECT * FROM folder_upload_entries WHERE operationId = :id AND prepared = 0 ORDER BY depth DESC, ordinal, documentId LIMIT 1")
    abstract suspend fun nextEntry(id: String): FolderUploadEntry?

    @Insert protected abstract suspend fun insertEntries(entries: List<FolderUploadEntry>)
    @Update protected abstract suspend fun updateEntry(entry: FolderUploadEntry)
    @Query("DELETE FROM folder_upload_entries WHERE operationId = :id")
    protected abstract suspend fun deleteEntries(id: String)

    /** Снимок каталога и отметка его завершения не могут разойтись после остановки процесса. */
    @Transaction
    open suspend fun checkpoint(entry: FolderUploadEntry, children: List<FolderUploadEntry> = emptyList()): Boolean {
        if (get(entry.operationId)?.state != FolderUploadPreparation.PREPARING) return false
        updateEntry(entry)
        insertEntries(children)
        return true
    }

    @Transaction
    open suspend fun start(entry: FolderUploadEntry) {
        if (get(entry.operationId)?.state == FolderUploadPreparation.PREPARING && entries(entry.operationId).isEmpty())
            insertEntries(listOf(entry))
    }

    @Query("SELECT * FROM manual_upload_jobs WHERE serverUrl = :server AND accountId = :account ORDER BY createdAt, id")
    protected abstract suspend fun allJobs(server: String, account: String): List<ManualUploadJob>
    @Transaction
    open suspend fun presentation(server: String, account: String): Pair<List<ManualUploadJob>, List<FolderUploadPreparation>> =
        allJobs(server, account) to list(server, account)

    @Query("SELECT treeUri FROM folder_upload_preparations")
    abstract suspend fun allUris(): List<String>
    @Query("SELECT * FROM folder_upload_preparations WHERE serverUrl = :server AND accountId = :account")
    abstract suspend fun list(server: String, account: String): List<FolderUploadPreparation>
    @Query("UPDATE folder_upload_preparations SET uploadedRootPath = :path WHERE operationId = :id AND state = 'PREPARING'")
    abstract suspend fun rootPath(id: String, path: List<Long>)
    @Query("SELECT * FROM manual_upload_jobs WHERE operationId = :id AND serverUrl = :server AND accountId = :account")
    protected abstract suspend fun files(id: String, server: String, account: String): List<ManualUploadJob>
    @Query("DELETE FROM manual_upload_jobs WHERE operationId = :id AND serverUrl = :server AND accountId = :account")
    protected abstract suspend fun deleteFiles(id: String, server: String, account: String)
    @Query("DELETE FROM folder_upload_preparations WHERE operationId = :id")
    protected abstract suspend fun delete(id: String)

    @Transaction
    open suspend fun clearFinished(id: String, server: String, account: String): List<String> {
        val row = get(id) ?: return emptyList()
        if (row.serverUrl != server || row.accountId != account ||
            row.state !in setOf(FolderUploadPreparation.COMPLETED, FolderUploadPreparation.CANCELLED)) return emptyList()
        val jobs = files(id, server, account)
        if (jobs.any { it.status !in setOf(ManualUploadJob.COMPLETED, ManualUploadJob.CANCELLED) }) return emptyList()
        deleteFiles(id, server, account)
        delete(id)
        return jobs.map { it.uri } + row.treeUri
    }

    @Insert abstract suspend fun insert(row: FolderUploadPreparation)
    @Query("SELECT * FROM folder_upload_preparations ORDER BY createdAt, operationId")
    abstract fun observeAll(): Flow<List<FolderUploadPreparation>>
    @Query("SELECT state FROM folder_upload_preparations WHERE operationId = :id")
    abstract fun observeState(id: String): Flow<String?>
    @Query("SELECT * FROM folder_upload_preparations WHERE operationId = :id")
    abstract suspend fun get(id: String): FolderUploadPreparation?
    @Query("SELECT * FROM folder_upload_preparations WHERE serverUrl = :server AND accountId = :account AND state IN ('QUEUED','PREPARING','WAITING') ORDER BY createdAt, operationId LIMIT 1")
    abstract suspend fun next(server: String, account: String): FolderUploadPreparation?
    @Query("UPDATE folder_upload_preparations SET state = :state, error = :error WHERE operationId = :id AND state IN ('QUEUED','PREPARING','WAITING')")
    abstract suspend fun activeState(id: String, state: String, error: String? = null): Int
    @Query("UPDATE folder_upload_preparations SET state = 'CANCELLED', error = NULL WHERE operationId = :id AND state != 'COMPLETED'")
    protected abstract suspend fun markCancelled(id: String): Int
    @Query("UPDATE folder_upload_preparations SET state = 'QUEUED', error = NULL WHERE operationId = :id AND state IN ('FAILED','CANCELLED')")
    protected abstract suspend fun markRetry(id: String): Int

    @Transaction
    open suspend fun cancel(id: String): Int = markCancelled(id).also {
        if (it > 0) deleteEntries(id)
    }

    /** Явный повтор перечитывает изменившийся источник; штатное продолжение сохраняет журнал. */
    @Transaction
    open suspend fun retry(id: String): Int = markRetry(id).also {
        if (it > 0) deleteEntries(id)
    }
    @Query("UPDATE folder_upload_preparations SET state = 'COMPLETED', error = NULL, fileCount = :count WHERE operationId = :id AND state = 'PREPARING'")
    protected abstract suspend fun complete(id: String, count: Int): Int
    @Insert protected abstract suspend fun insertFiles(files: List<ManualUploadJob>)

    /** Отмена и передача конкурируют за одну транзакцию; повтор не создаёт вторую группу. */
    @Transaction
    open suspend fun handoff(id: String, files: List<ManualUploadJob>): Boolean {
        val row = get(id) ?: return false
        require(files.all { it.operationId == id && it.serverUrl == row.serverUrl && it.accountId == row.accountId })
        if (complete(id, files.size) == 0) return false
        insertFiles(files)
        deleteEntries(id)
        return true
    }
}
