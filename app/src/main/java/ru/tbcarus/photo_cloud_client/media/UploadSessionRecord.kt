package ru.tbcarus.photo_cloud_client.media

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/** Независима от media_files: исчезновение строки Camera не теряет право отменить сессию Server. */
@Entity(
    tableName = "upload_sessions",
    indices = [Index(value = ["serverUrl", "accountId", "sourceKind", "sourceId"])]
)
data class UploadSessionRecord(
    @PrimaryKey val clientRequestId: String,
    val serverUrl: String,
    val accountId: String,
    val sourceKind: String,
    val sourceId: String,
    val uri: String,
    val folderId: Long,
    val originalFilename: String,
    val size: Long,
    val lastModified: Long,
    val originalMode: Boolean,
    val checksum: String,
    val serverSessionId: String? = null,
    val confirmedOffset: Long = 0,
    val cancelPending: Boolean = false,
    val collection: MediaCollection = MediaCollection.IMAGE,
    val backupSource: String? = null,
    val capturedAt: String? = null,
    /** Ответственный: 0 — передающая очередь; >0 — срок GET в мс Unix; -1 — отложенная сверка. */
    @androidx.room.ColumnInfo(defaultValue = "0") val nextPollAt: Long = PublicationState.TRANSFERRING,
    val finalizingStartedAt: Long? = null
)

/** Байты больше не принадлежат передающему Worker, включая отложенные спорные исходы. */
val UploadSessionRecord.publicationOwned: Boolean get() = nextPollAt != PublicationState.TRANSFERRING
/** Только эти UUID занимают общий лимит ожиданий публикации. */
val UploadSessionRecord.activePublication: Boolean get() = nextPollAt > PublicationState.TRANSFERRING
/** После полной сверки нет подтверждённой копии; новые байты требуют явного повтора. */
val UploadSessionRecord.reconciliationDeferred: Boolean get() = nextPollAt == PublicationState.DEFERRED

/** Устойчивые обозначения Room 19; положительные значения остаются сроками GET. */
object PublicationState {
    /** Передающая очередь отвечает за сессию до возможного complete. */
    const val TRANSFERRING = 0L
    /** Сверка отложена без занятия активного места; UUID сохраняется. */
    const val DEFERRED = -1L
}

@Dao
interface UploadSessionDao {
    /** Все аккаунты телефона: потеря доступа сама по себе место ожидания не освобождает. */
    @Query("SELECT COUNT(*) FROM upload_sessions WHERE nextPollAt > " + PublicationState.TRANSFERRING)
    suspend fun countActivePublications(): Int
    @Query("UPDATE upload_sessions SET serverSessionId = :sessionId WHERE clientRequestId = :requestId AND (serverSessionId IS NULL OR serverSessionId = :sessionId)")
    suspend fun rememberServerId(requestId: String, sessionId: String)

    @Query("SELECT * FROM upload_sessions WHERE nextPollAt != " + PublicationState.TRANSFERRING + " ORDER BY nextPollAt, rowid")
    fun observePublication(): kotlinx.coroutines.flow.Flow<List<UploadSessionRecord>>

    @Query("SELECT * FROM upload_sessions WHERE serverUrl = :serverUrl AND accountId = :accountId AND nextPollAt > " + PublicationState.TRANSFERRING + " ORDER BY nextPollAt, rowid")
    suspend fun awaitingPublication(serverUrl: String, accountId: String): List<UploadSessionRecord>

    @Query("UPDATE upload_sessions SET nextPollAt = :at, finalizingStartedAt = :startedAt WHERE clientRequestId = :requestId")
    suspend fun schedulePoll(requestId: String, at: Long, startedAt: Long?)

    @Query("UPDATE upload_sessions SET nextPollAt = :at WHERE clientRequestId = :requestId")
    suspend fun deferPoll(requestId: String, at: Long)

    @Query("SELECT * FROM upload_sessions WHERE clientRequestId = :requestId")
    suspend fun get(requestId: String): UploadSessionRecord?
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: UploadSessionRecord)

    @Query("SELECT * FROM upload_sessions WHERE serverUrl = :serverUrl AND accountId = :accountId AND sourceKind = :kind AND sourceId = :sourceId ORDER BY rowid DESC")
    suspend fun forSource(serverUrl: String, accountId: String, kind: String, sourceId: String): List<UploadSessionRecord>

    @Query("SELECT * FROM upload_sessions WHERE serverUrl = :serverUrl AND accountId = :accountId ORDER BY rowid ASC")
    suspend fun forAccount(serverUrl: String, accountId: String): List<UploadSessionRecord>

    @Query("UPDATE upload_sessions SET serverSessionId = :sessionId, confirmedOffset = :offset WHERE clientRequestId = :requestId AND cancelPending = 0")
    suspend fun setServerState(requestId: String, sessionId: String, offset: Long): Int

    @Query("UPDATE upload_sessions SET confirmedOffset = :offset WHERE clientRequestId = :requestId AND cancelPending = 0")
    suspend fun setOffset(requestId: String, offset: Long): Int

    @Query("UPDATE upload_sessions SET cancelPending = 1 WHERE clientRequestId = :requestId")
    suspend fun requestCancel(requestId: String)

    @Query("UPDATE upload_sessions SET cancelPending = 1 WHERE sourceKind = 'SAF' AND serverUrl = :serverUrl AND accountId = :accountId AND backupSource = :sourceUuid")
    suspend fun requestCancelSafSource(serverUrl: String, accountId: String, sourceUuid: String)

    @Query("DELETE FROM upload_sessions WHERE clientRequestId = :requestId")
    suspend fun delete(requestId: String)
}
