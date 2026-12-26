package ru.tbcarus.photo_cloud_client.media

import ru.tbcarus.photo_cloud_client.media.AutomaticBackupPause

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import ru.tbcarus.photo_cloud_client.api.CreateUploadSessionRequest
import ru.tbcarus.photo_cloud_client.api.UploadSessionDto
import ru.tbcarus.photo_cloud_client.api.UploadSessionService
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.backup.BackupFile
import ru.tbcarus.photo_cloud_client.backup.SafUploadSource
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadJob
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadSource
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadDao
import ru.tbcarus.photo_cloud_client.core.network.ApiErrorParser
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

sealed interface ResumableResult {
    data class Complete(val file: FileItemDto) : ResumableResult
    data object Progress : ResumableResult
    data class Waiting(val delayMs: Long) : ResumableResult
    data object Retry : ResumableResult
    data object ChecksumMismatch : ResumableResult
    data object SourceChanged : ResumableResult
    data object ManagedTree : ResumableResult
    data class Failed(val reason: FailureReason, val detail: String? = null) : ResumableResult
}

/** Устойчивый протокол Camera и SAF с отдельными адаптерами байтов. */
@Singleton
class ResumableUpload @Inject constructor(
    private val sessions: UploadSessionDao,
    private val mediaFiles: MediaFileDao,
    private val accounts: BackupAccountProvider,
    private val api: ApiServiceFactory,
    private val source: CameraUploadSource,
    private val wifi: WifiUploadNetwork
) {
    @Inject lateinit var backupPause: AutomaticBackupPause
    @Inject lateinit var automaticBackupNetwork: AutomaticBackupNetwork
    @Inject lateinit var safSource: SafUploadSource
    @Inject lateinit var manualSource: ManualUploadSource
    @Inject lateinit var manualJobs: ManualUploadDao

    internal var wallTime: () -> Long = System::currentTimeMillis
    internal var pollDelay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }

    private suspend fun schedulePoll(record: UploadSessionRecord): UploadSessionRecord {
        val now = wallTime()
        // Записи П01 без начала ожидания сохраняют прежний редкий опрос.
        val start = record.finalizingStartedAt ?: now.takeIf { record.nextPollAt == 0L }
        val next = FinalizingPollPolicy.nextAt(start, now, record.nextPollAt)
        sessions.schedulePoll(record.clientRequestId, next, start)
        return record.copy(nextPollAt = next, finalizingStartedAt = start)
    }

    private suspend fun awaitPoll(record: UploadSessionRecord, budget: WorkBudget): ResumableResult.Waiting? {
        val waitMs = FinalizingPollPolicy.delayMs(record.nextPollAt, wallTime())
        if (waitMs > 0) {
            if (!FinalizingPollPolicy.isShort(record.finalizingStartedAt, record.nextPollAt) || budget.remainingMs() <= waitMs)
                return ResumableResult.Waiting(waitMs)
            pollDelay(waitMs)
            currentCoroutineContext().ensureActive()
        }
        val remaining = FinalizingPollPolicy.delayMs(record.nextPollAt, wallTime())
        return if (remaining > 0 || budget.isExhausted()) ResumableResult.Waiting(remaining) else null
    }

    suspend fun awaitingPublication(kind: String, sourceId: String? = null): Boolean {
        val account = accounts.current() ?: return false
        return sessions.forAccount(account.serverUrl, account.accountId).any {
            it.sourceKind == kind && (sourceId == null || it.sourceId == sourceId) && it.nextPollAt > 0
        }
    }

    private suspend fun finishManual(record: UploadSessionRecord, file: FileItemDto?): ResumableResult {
        if (!::manualJobs.isInitialized) return ResumableResult.Retry
        if (file != null && ((file.id ?: 0) <= 0 || !file.checksum.equals(record.checksum, ignoreCase = true)))
            return ResumableResult.Retry
        if (!manualJobs.finishSession(record.sourceId, record.clientRequestId, file != null)) return ResumableResult.Retry
        return file?.let { ResumableResult.Complete(it) } ?: ResumableResult.Progress
    }

    private suspend fun service(account: BackupAccount): UploadSessionService {
        if (accounts.current() != account) throw IOException("Сессия или Server изменились")
        val network = (if (::automaticBackupNetwork.isInitialized) automaticBackupNetwork.current() else wifi.current())
            ?: throw IOException("Нет разрешённой сети для автоматического backup")
        return api.authUploadSessionService(account.serverUrl, network)
    }

    private suspend fun manualService(account: BackupAccount): UploadSessionService {
        if (accounts.current() != account) throw IOException("Сессия или Server изменились")
        return api.authUploadSessionService(account.serverUrl)
    }

    /** Ручная очередь владеет своим UUID задания; requestId сессии меняется только после подтверждённого истечения. */
    suspend fun manual(job: ManualUploadJob, budget: WorkBudget, cancelled: suspend () -> Boolean,
                       onOffset: suspend (Long) -> Unit): ResumableResult {
        if (!::manualSource.isInitialized) return ResumableResult.Retry
        val requestId = job.sessionRequestId ?: return ResumableResult.Retry
        val checksum = job.checksum ?: return ResumableResult.SourceChanged
        val account = BackupAccount(job.serverUrl, job.accountId)
        if (accounts.current() != account) return ResumableResult.Retry
        var record = sessions.get(requestId)
        if (record == null) {
            record = UploadSessionRecord(requestId, job.serverUrl, job.accountId, "MANUAL", job.id,
                job.uri, job.folderId, job.name, job.size ?: return ResumableResult.SourceChanged,
                job.lastModified ?: 0L, false, checksum)
            when (manualSource.currentState(record)) {
                CameraSourceState.Current -> Unit
                CameraSourceState.Unavailable -> return ResumableResult.Retry
                CameraSourceState.Changed, CameraSourceState.Missing -> return ResumableResult.SourceChanged
            }
            sessions.insert(record)
        }
        return transfer(record, account, manualSource, budget, cancelled, onOffset)
    }

    suspend fun manualRecord(requestId: String): UploadSessionRecord? = sessions.get(requestId)

    suspend fun requestManualCancel(requestId: String) = sessions.requestCancel(requestId)

    suspend fun cleanupManual(account: BackupAccount, budget: WorkBudget): Boolean {
        for (record in sessions.forAccount(account.serverUrl, account.accountId)) {
            if (record.sourceKind != "MANUAL" || !record.cancelPending) continue
            if (::manualJobs.isInitialized && manualJobs.get(record.sourceId)?.status in
                setOf(ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING)) continue
            if (budget.isExhausted()) return false
            when (cancelManual(record.clientRequestId, budget)) {
                is ResumableResult.Complete -> Unit
                ResumableResult.Progress -> Unit
                else -> return false
            }
        }
        return true
    }

    suspend fun cancelManual(requestId: String, budget: WorkBudget = WorkBudget.UNLIMITED): ResumableResult {
        var record = sessions.get(requestId) ?: run {
            // Старая версия клиента могла удалить локальную сессию до фиксации задания.
            // Восстанавливаем тот же UUID для сверки create; отсутствие строки не доказывает исход.
            if (!::manualJobs.isInitialized) return ResumableResult.Retry
            val job = manualJobs.bySession(requestId) ?: return ResumableResult.Retry
            UploadSessionRecord(requestId, job.serverUrl, job.accountId, "MANUAL", job.id, job.uri,
                job.folderId, job.name, job.size ?: return ResumableResult.Retry, job.lastModified ?: 0,
                false, job.checksum ?: return ResumableResult.Retry).also { sessions.insert(it) }
        }
        val account = BackupAccount(record.serverUrl, record.accountId)
        if (accounts.current() != account) return ResumableResult.Retry
        return try {
            sessions.requestCancel(requestId)
            while (true) {
                currentCoroutineContext().ensureActive()
                if (record.nextPollAt > 0) {
                    awaitPoll(record, budget)?.let { return it }
                    record = schedulePoll(record)
                } else if (budget.isExhausted()) return ResumableResult.Waiting(0)
                val id = record.serverSessionId ?: run {
                    val created = manualService(account).create(record.createRequest()).await()
                    if (!created.isSuccessful) return ResumableResult.Retry
                    val state = created.body()?.valid(record.size) ?: return ResumableResult.Retry
                    state.id!!
                }
                val response = manualService(account).cancel(id).await()
                if (response.isSuccessful) {
                    return finishManual(record, null)
                }
                if (response.code() != 409) return ResumableResult.Retry
                val state = manualService(account).get(id).await()
                if (!state.isSuccessful) return ResumableResult.Retry
                when (state.body()?.state) {
                    "COMPLETED" -> return state.body()?.result?.let { finishManual(record, it) } ?: ResumableResult.Retry
                    "CANCELLED", "EXPIRED", "FAILED" -> return finishManual(record, null)
                    "FINALIZING" -> if (record.nextPollAt == 0L) record = schedulePoll(record)
                    else -> return ResumableResult.Retry
                }
            }
            @Suppress("UNREACHABLE_CODE")
            ResumableResult.Retry
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ResumableResult.Retry
        }
    }

    /** Сохраняет записи удалённых/изменённых файлов до подтверждённой отмены на том же Server и аккаунте. */
    suspend fun cleanupOrphans(budget: WorkBudget = WorkBudget.UNLIMITED): Boolean {
        val account = accounts.current() ?: return false
        for (record in sessions.forAccount(account.serverUrl, account.accountId).filter { it.sourceKind == "CAMERA" }) {
            if (budget.isExhausted()) return false
            val file = mediaFiles.getByUri(record.sourceId)
            val state = source.state(record)
            val stale = file == null || file.status == MediaFileStatus.SYNCED || file.uri != record.uri ||
                file.collection != record.collection ||
                file.displayName.ifBlank { "file_${file.mediaStoreId}" } != record.originalFilename ||
                file.size != record.size || file.lastModified != record.lastModified ||
                file.checksum?.lowercase() != record.checksum ||
                state is CameraSourceState.Changed || state is CameraSourceState.Missing
            if (stale || record.cancelPending) {
                sessions.requestCancel(record.clientRequestId)
                if (!cancel(record, account)) return false
            }
        }
        return true
    }

    suspend fun camera(file: MediaFile, folderId: Long, budget: WorkBudget, isPaused: suspend () -> Boolean): ResumableResult {
        val checksum = file.checksum?.lowercase() ?: return ResumableResult.SourceChanged
        val account = accounts.current() ?: return ResumableResult.Retry
        val sourceId = file.uri
        val originalMode = file.collection == MediaCollection.IMAGE && source.originalMode()
        val records = sessions.forSource(account.serverUrl, account.accountId, "CAMERA", sourceId)
        for (old in records) {
            if (old.cancelPending || old.uri != file.uri || old.folderId != folderId ||
                old.originalFilename != file.displayName.ifBlank { "file_${file.mediaStoreId}" } ||
                old.size != file.size || old.lastModified != file.lastModified ||
                old.checksum != checksum || old.originalMode != originalMode) {
                sessions.requestCancel(old.clientRequestId)
                if (!cancel(old, account)) return ResumableResult.Retry
            }
        }
        var record = records.firstOrNull { !it.cancelPending && it.uri == file.uri && it.folderId == folderId &&
            it.originalFilename == file.displayName.ifBlank { "file_${file.mediaStoreId}" } &&
            it.size == file.size && it.lastModified == file.lastModified && it.checksum == checksum &&
            it.originalMode == originalMode }
        if (record == null) {
            record = UploadSessionRecord(
                clientRequestId = UUID.randomUUID().toString(), serverUrl = account.serverUrl,
                accountId = account.accountId, sourceKind = "CAMERA", sourceId = sourceId,
                uri = file.uri, folderId = folderId,
                originalFilename = file.displayName.ifBlank { "file_${file.mediaStoreId}" },
                size = file.size, lastModified = file.lastModified,
                originalMode = originalMode, checksum = checksum, collection = file.collection,
                capturedAt = file.videoCapturedAt()
            )
            when (source.state(record)) {
                CameraSourceState.Current -> sessions.insert(record)
                CameraSourceState.Missing, CameraSourceState.Changed -> return ResumableResult.SourceChanged
                CameraSourceState.Unavailable -> return ResumableResult.Retry
            }
        }
        return transfer(record, account, source, budget, isPaused)
    }

    /** Отменяет только подтверждённо устаревшие SAF-сессии; временный отказ провайдера сохраняет запись. */
    suspend fun cleanupSaf(budget: WorkBudget = WorkBudget.UNLIMITED): Boolean {
        if (!::safSource.isInitialized) return true
        val account = accounts.current() ?: return false
        for (record in sessions.forAccount(account.serverUrl, account.accountId).filter { it.sourceKind == "SAF" }) {
            if (budget.isExhausted()) return false
            if (safSource.publicationBlocked(record)) continue
            val state = safSource.currentState(record)
            if (record.cancelPending || state is CameraSourceState.Missing || state is CameraSourceState.Changed) {
                sessions.requestCancel(record.clientRequestId)
                if (!cancel(record, account) && !safSource.publicationBlocked(record)) return false
            }
        }
        return true
    }

    suspend fun saf(file: BackupFile, sourceUuid: String, uri: String, folderId: Long,
                    budget: WorkBudget, isPaused: suspend () -> Boolean): ResumableResult {
        if (!::safSource.isInitialized) return ResumableResult.Retry
        val account = accounts.current() ?: return ResumableResult.Retry
        val checksum = file.checksum?.lowercase() ?: return ResumableResult.SourceChanged
        val records = sessions.forSource(account.serverUrl, account.accountId, "SAF", file.id.toString())
        for (old in records) {
            if (old.cancelPending || old.backupSource != sourceUuid || old.uri != uri || old.folderId != folderId ||
                old.originalFilename != file.name || old.size != file.size || old.lastModified != (file.lastModified ?: 0L) ||
                old.checksum != checksum) {
                sessions.requestCancel(old.clientRequestId)
                if (!cancel(old, account)) return ResumableResult.Retry
                // Отмена могла закрепить COMPLETED старой версии: движок должен перечитать BackupFile.
                return ResumableResult.SourceChanged
            }
        }
        var record = records.firstOrNull { !it.cancelPending && it.backupSource == sourceUuid && it.uri == uri &&
            it.folderId == folderId && it.originalFilename == file.name && it.size == file.size &&
            it.lastModified == (file.lastModified ?: 0L) && it.checksum == checksum }
        if (record == null) {
            record = UploadSessionRecord(
                clientRequestId = UUID.randomUUID().toString(), serverUrl = account.serverUrl,
                accountId = account.accountId, sourceKind = "SAF", sourceId = file.id.toString(),
                uri = uri, folderId = folderId, originalFilename = file.name, size = file.size!!,
                lastModified = file.lastModified ?: 0L, originalMode = false, checksum = checksum,
                backupSource = sourceUuid
            )
            when (safSource.currentState(record)) {
                CameraSourceState.Current -> sessions.insert(record)
                CameraSourceState.Missing, CameraSourceState.Changed -> return ResumableResult.SourceChanged
                CameraSourceState.Unavailable -> return ResumableResult.Retry
            }
        }
        return transfer(record, account, safSource, budget, isPaused)
    }

    private suspend fun transfer(initial: UploadSessionRecord, account: BackupAccount, bytes: UploadByteSource, budget: WorkBudget,
                                 isPaused: suspend () -> Boolean, onOffset: suspend (Long) -> Unit = {}): ResumableResult {
        var record = initial
        var admitted = record.sourceKind == "MANUAL" || record.nextPollAt > 0
        var lastConflictOffset: Long? = null
        var uncertainCompleteAttempts = 0
        fun pending() = ResumableResult.Retry
        while (true) {
            currentCoroutineContext().ensureActive()
            if (record.nextPollAt > 0) {
                awaitPoll(record, budget)?.let { return it }
                // Срок следующей сверки записан до GET: смерть процесса не создаёт повторный опрос.
                record = schedulePoll(record)
            } else if (budget.isExhausted()) return ResumableResult.Progress
            when (bytes.currentState(record)) {
                CameraSourceState.Missing, CameraSourceState.Changed -> {
                    if (record.sourceKind == "MANUAL" && ::manualJobs.isInitialized)
                        manualJobs.failIfActive(record.sourceId, "Исходный файл изменился или недоступен")
                    sessions.requestCancel(record.clientRequestId)
                    return if (cancel(record, account, budget)) ResumableResult.SourceChanged else pending()
                }
                CameraSourceState.Unavailable -> return pending()
                CameraSourceState.Current -> Unit
            }
            val remote = try {
                val call = if (record.serverSessionId == null) {
                    (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).create(record.createRequest())
                } else {
                    (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).get(record.serverSessionId)
                }
                val response = if (!admitted && ::backupPause.isInitialized) backupPause.sendFirst(call) else call.await()
                admitted = true
                if (response.code() == 404 && record.serverSessionId != null) {
                    return pending()
                }
                if (!response.isSuccessful) {
                    val result = failure(response)
                    if (result is ResumableResult.Failed) sessions.requestCancel(record.clientRequestId)
                    return if (result == ResumableResult.Retry) pending() else result
                }
                response.body()?.valid(record.size) ?: return pending()
            } catch (_: AutomaticBackupPause.Paused) {
                return ResumableResult.Progress
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return pending()
            }
            if (sessions.setServerState(record.clientRequestId, remote.id!!, remote.confirmedOffset!!) == 0) {
                return pending()
            }
            onOffset(remote.confirmedOffset!!)
            record = record.copy(serverSessionId = remote.id, confirmedOffset = remote.confirmedOffset)
            when (remote.state) {
                "COMPLETED" -> {
                    val result = remote.result ?: return pending()
                    if (record.sourceKind == "SAF" && !safSource.published(record, result))
                        return ResumableResult.Failed(FailureReason.HTTP_409, SafUploadSource.PUBLICATION_CONFLICT)
                    return ResumableResult.Complete(result)
                }
                "FAILED" -> {
                    // Сохраняем терминальную SAF-сессию до сверки назначения, иначе новый UUID отправит все байты снова.
                    if (record.sourceKind == "SAF" && remote.error != "CHECKSUM_MISMATCH")
                        return ResumableResult.Failed(FailureReason.HTTP_409, remote.error ?: "UPLOAD_FAILED")
                    if (record.sourceKind != "MANUAL") sessions.delete(record.clientRequestId)
                    return if (remote.error == "CHECKSUM_MISMATCH") ResumableResult.ChecksumMismatch
                    else if (record.sourceKind == "MANUAL") ResumableResult.Failed(FailureReason.HTTP_409)
                    else pending() // Терминальная сессия не продолжима; новый UUID создаётся в следующем прогоне.
                }
                "EXPIRED" -> {
                    if (record.sourceKind == "MANUAL") {
                        if (!::manualJobs.isInitialized) return ResumableResult.Retry
                        if (!manualJobs.restartExpired(record.sourceId, record.clientRequestId, UUID.randomUUID().toString()))
                            return ResumableResult.Progress
                    } else sessions.delete(record.clientRequestId)
                    return ResumableResult.Progress
                }
                "CANCELLED" -> {
                    if (record.sourceKind == "MANUAL") return finishManual(record, null)
                    sessions.delete(record.clientRequestId)
                    return ResumableResult.Progress
                }
                "FINALIZING" -> {
                    if (record.nextPollAt == 0L) record = schedulePoll(record)
                    continue
                }
                "UPLOADING" -> Unit
                else -> return pending()
            }
            val offset = remote.confirmedOffset!!
            currentCoroutineContext().ensureActive()
            if (budget.isExhausted()) return ResumableResult.Progress
            if (isPaused()) return ResumableResult.Progress
            if (offset == record.size) {
                try {
                    val response = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).complete(remote.id!!).await()
                    if (!response.isSuccessful) {
                        val result = failure(response)
                        return if (result == ResumableResult.Retry) pending() else result
                    }
                    // Даже после 202/потерянного ответа состояние уточняется GET.
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (++uncertainCompleteAttempts > 2) return pending()
                    continue // Потерянный ответ complete уточняется GET в начале цикла.
                }
                continue
            }
            val length = min(min(SyncConfig.RESUMABLE_CHUNK_BYTES, remote.maxChunkSizeBytes ?: 0), record.size - offset)
            if (length <= 0) return pending()
            val response = try {
                (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).patch(remote.id!!, offset, ChunkBody(bytes, record, offset, length)).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Исход неизвестен: следующий цикл начнётся с GET, без повторной отправки старого offset.
                try {
                    val state = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).get(remote.id!!).await()
                    val confirmed = state.body()?.confirmedOffset
                    if (state.isSuccessful && confirmed != null && confirmed > offset) {
                        sessions.setOffset(record.clientRequestId, confirmed)
                        onOffset(confirmed)
                        continue
                    }
                    return pending()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    return pending()
                }
            }
            if (!response.isSuccessful) {
                if (response.code() == 409) {
                    val reason = ApiErrorParser.parse(response)
                    if (reason == "OFFSET_MISMATCH" && lastConflictOffset != offset) {
                        lastConflictOffset = offset
                        continue
                    }
                    return pending()
                }
                val result = failure(response)
                if (result is ResumableResult.Failed) sessions.requestCancel(record.clientRequestId)
                return if (result == ResumableResult.Retry) pending() else result
            }
            val acknowledged = response.body()?.valid(record.size) ?: return pending()
            if (acknowledged.confirmedOffset!! <= offset) return pending()
            sessions.setOffset(record.clientRequestId, acknowledged.confirmedOffset)
            onOffset(acknowledged.confirmedOffset!!)
            lastConflictOffset = null
        }
    }

    private suspend fun cancel(record: UploadSessionRecord, account: BackupAccount, budget: WorkBudget = WorkBudget.UNLIMITED): Boolean {
        if (record.sourceKind == "MANUAL") return when (cancelManual(record.clientRequestId, budget)) {
            is ResumableResult.Complete, ResumableResult.Progress -> true
            else -> false
        }
        return try {
            val id = record.serverSessionId ?: run {
                val response = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).create(record.createRequest()).await()
                if (!response.isSuccessful) return false
                val remote = response.body()?.valid(record.size) ?: return false
                sessions.setServerState(record.clientRequestId, remote.id!!, remote.confirmedOffset!!)
                remote.id!!
            }
            val response = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).cancel(id).await()
            val completed = if (response.code() == 409) {
                val state = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).get(id).await()
                if (record.sourceKind == "SAF" && state.isSuccessful) {
                    when (state.body()?.state) {
                        "COMPLETED" -> return state.body()?.result?.let { safSource.published(record, it) } ?: false
                        "FAILED", "CANCELLED", "EXPIRED" -> { sessions.delete(record.clientRequestId); return true }
                        else -> return false // FINALIZING ещё может опубликовать файл.
                    }
                }
                state.isSuccessful && state.body()?.state == "COMPLETED"
            } else false
            if (response.isSuccessful || response.code() == 404 || completed) {
                sessions.delete(record.clientRequestId)
                true
            } else false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun forget(requestId: String) = sessions.delete(requestId)

    suspend fun markSafSourceCancel(serverUrl: String, accountId: String, sourceUuid: String) =
        sessions.requestCancelSafSource(serverUrl, accountId, sourceUuid)

    suspend fun markSafFileCancel(file: BackupFile) {
        val account = accounts.current() ?: return
        sessions.forSource(account.serverUrl, account.accountId, "SAF", file.id.toString())
            .forEach { sessions.requestCancel(it.clientRequestId) }
    }

    /** Для продолжения уже созданной сессии повторное чтение всего большого файла не требуется. */
    suspend fun savedSafChecksum(file: BackupFile, sourceUuid: String, uri: String, folderId: Long): String? {
        val account = accounts.current() ?: return null
        return sessions.forSource(account.serverUrl, account.accountId, "SAF", file.id.toString())
            .firstOrNull { !it.cancelPending && it.backupSource == sourceUuid && it.uri == uri &&
                it.folderId == folderId && it.originalFilename == file.name && it.size == file.size &&
                it.lastModified == (file.lastModified ?: 0L) }?.checksum
    }

    suspend fun forgetSaf(file: BackupFile) {
        val account = accounts.current() ?: return
        sessions.forSource(account.serverUrl, account.accountId, "SAF", file.id.toString())
            .filter { it.checksum == file.checksum?.lowercase() }
            .forEach { sessions.delete(it.clientRequestId) }
    }

    suspend fun forgetBySource(file: MediaFile) {
        val account = accounts.current() ?: return
        sessions.forSource(account.serverUrl, account.accountId, "CAMERA", file.uri)
            .filter { it.checksum == file.checksum?.lowercase() && it.size == file.size && it.lastModified == file.lastModified }
            .forEach { sessions.delete(it.clientRequestId) }
    }

    private fun UploadSessionRecord.createRequest() = CreateUploadSessionRequest(
        clientRequestId, folderId, originalFilename, size, checksum, backupSource, capturedAt
    )

    private fun UploadSessionDto.valid(size: Long): UploadSessionDto? =
        takeIf { !id.isNullOrBlank() && confirmedOffset != null && confirmedOffset in 0..size && !state.isNullOrBlank() }

    private fun failure(response: Response<*>): ResumableResult = when (response.code()) {
        400 -> ResumableResult.Failed(FailureReason.HTTP_400)
        413 -> ResumableResult.Failed(FailureReason.HTTP_413)
        409 -> if (ApiErrorParser.parse(response) == "FOLDER_MANAGED") ResumableResult.ManagedTree else ResumableResult.Retry
        else -> { ApiErrorParser.read(response); ResumableResult.Retry }
    }
}

private class ChunkBody(
    private val source: UploadByteSource,
    private val record: UploadSessionRecord,
    private val offset: Long,
    private val length: Long
) : RequestBody() {
    override fun contentType() = "application/octet-stream".toMediaType()
    override fun contentLength(): Long = length
    override fun writeTo(sink: BufferedSink) {
        source.open(record, offset).use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = length
            while (remaining > 0) {
                val read = input.read(buffer, 0, min(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw IOException("Исходный файл закончился во время блока")
                sink.write(buffer, 0, read)
                remaining -= read
            }
        }
    }
}

/** Retrofit Call отменяется сразу при остановке Worker; новый Call открывает поток заново. */
private suspend fun <T> Call<T>.await(): Response<T> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback<T> {
        override fun onResponse(call: Call<T>, response: Response<T>) {
            if (continuation.isActive) continuation.resume(response)
        }
        override fun onFailure(call: Call<T>, error: Throwable) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    })
}
