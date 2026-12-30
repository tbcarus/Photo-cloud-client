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
    @Inject lateinit var publicationScheduler: PublicationScheduler
    @Inject lateinit var publicationReceipt: PublicationReceipt
    @Inject lateinit var manualRemote: ru.tbcarus.photo_cloud_client.transfer.TransferRemote
    @Inject lateinit var backupRemote: ru.tbcarus.photo_cloud_client.backup.FolderBackupRemote

    internal var wallTime: () -> Long = System::currentTimeMillis

    private suspend fun schedulePoll(record: UploadSessionRecord): UploadSessionRecord {
        val now = wallTime()
        // Записи П01 без начала ожидания сохраняют прежний редкий опрос.
        val start = record.finalizingStartedAt ?: now.takeIf { !record.publicationOwned }
        val next = FinalizingPollPolicy.nextAt(start, now, record.nextPollAt)
        sessions.schedulePoll(record.clientRequestId, next, start)
        return record.copy(nextPollAt = next, finalizingStartedAt = start)
    }

    private suspend fun handoff(record: UploadSessionRecord): ResumableResult.Waiting {
        record.serverSessionId?.let { sessions.rememberServerId(record.clientRequestId, it) }
        if (!record.publicationOwned) sessions.schedulePoll(record.clientRequestId,
            wallTime().coerceAtLeast(1), wallTime())
        if (::publicationScheduler.isInitialized) publicationScheduler.signal()
        return ResumableResult.Waiting(0)
    }

    suspend fun recoverPublication() {
        if (::publicationScheduler.isInitialized) publicationScheduler.signal()
    }

    /** Отложенные исходы проверяются один раз на внешний запуск, без возврата в активный лимит. */
    suspend fun reconcileDeferred(kind: String, budget: WorkBudget) {
        val account = accounts.current() ?: return
        for (saved in sessions.forAccount(account.serverUrl, account.accountId)) {
            if (saved.sourceKind != kind || !saved.reconciliationDeferred || budget.isExhausted()) continue
            UploadSessionLocks.withSession(saved.clientRequestId) {
                val record = sessions.get(saved.clientRequestId) ?: return@withSession
                if (!record.reconciliationDeferred || accounts.current() != account) return@withSession
                try { reconcilePublication(record, budget) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Сверка остаётся отложенной, UUID сохраняется. */ }
            }
        }
    }

    /** Единственный путь GET после передачи ответственности, без открытия байтов и повторного hash. */
    internal suspend fun pollPublication(requestId: String, budget: WorkBudget): ResumableResult =
        UploadSessionLocks.withSession(requestId) {
            var record = sessions.get(requestId) ?: return@withSession ResumableResult.Progress
            if (!record.activePublication || record.nextPollAt > wallTime() || budget.isExhausted())
                return@withSession ResumableResult.Waiting(FinalizingPollPolicy.delayMs(record.nextPollAt, wallTime()))
            val account = BackupAccount(record.serverUrl, record.accountId)
            if (accounts.current() != account) return@withSession ResumableResult.Retry
            record = schedulePoll(record)
            try {
                val service = if (record.sourceKind == "MANUAL") manualService(account) else service(account)
                val id = record.serverSessionId ?: return@withSession retryPublication(record)
                val response = service.get(id).await()
                if (accounts.current() != account) return@withSession ResumableResult.Retry
                if (response.code() == 404) return@withSession reconcilePublication(record, budget)
                if (!response.isSuccessful) return@withSession retryPublication(record)
                val remote = response.body()?.valid(record.size)
                if (remote == null || remote.id != id) return@withSession retryPublication(record)
                val result = when (remote.state) {
                    "COMPLETED" -> publish(record, remote.result)
                    "FINALIZING" -> ResumableResult.Waiting(FinalizingPollPolicy.delayMs(record.nextPollAt, wallTime()))
                    "UPLOADING" -> {
                        if (record.cancelPending || (record.sourceKind == "MANUAL" && ::manualJobs.isInitialized &&
                                manualJobs.get(record.sourceId)?.status == ManualUploadJob.CANCEL_PENDING)) {
                            val cancelled = service.cancel(id).await()
                            if (cancelled.isSuccessful) terminalPublication(record, "CANCELLED")
                            else retryPublication(record)
                        } else {
                            // complete не был принят. Следующий передающий прогон сверит offset тем же UUID.
                            sessions.schedulePoll(requestId, PublicationState.TRANSFERRING, null)
                            ResumableResult.Progress
                        }
                    }
                    "EXPIRED", "CANCELLED", "FAILED" -> terminalPublication(record, remote.state!!, remote.error)
                    else -> retryPublication(record)
                }
                if (result is ResumableResult.Complete || result == ResumableResult.Progress || result is ResumableResult.Failed)
                    if (::publicationReceipt.isInitialized) publicationReceipt.wake(record, result is ResumableResult.Complete)
                result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                retryPublication(record)
            }
        }

    private suspend fun retryPublication(record: UploadSessionRecord): ResumableResult {
        // Сетевой сбой/UPLOAD_BUSY не расходует быстрые целевые интервалы других сессий.
        if (record.activePublication)
            sessions.deferPoll(record.clientRequestId, wallTime() + androidx.work.WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS)
        return ResumableResult.Retry
    }

    private suspend fun publish(record: UploadSessionRecord, file: FileItemDto?): ResumableResult {
        if (file == null || (file.id ?: 0) <= 0 || !file.checksum.equals(record.checksum, ignoreCase = true))
            return retryPublication(record)
        val applied = if (::publicationReceipt.isInitialized) publicationReceipt.complete(record, file)
        else when (record.sourceKind) {
            "SAF" -> safSource.published(record, file)
            "MANUAL" -> finishManual(record, file) is ResumableResult.Complete
            else -> false
        }
        if (!applied && record.sourceKind == "SAF" && safSource.publicationBlocked(record)) {
            sessions.deferPoll(record.clientRequestId, PublicationState.DEFERRED)
            return ResumableResult.Failed(FailureReason.HTTP_409, SafUploadSource.PUBLICATION_CONFLICT)
        }
        return if (applied) ResumableResult.Complete(file) else retryPublication(record)
    }

    private suspend fun completed(record: UploadSessionRecord, file: FileItemDto?): ResumableResult {
        if (file == null) return ResumableResult.Retry
        if (::publicationReceipt.isInitialized && (file.id ?: 0) > 0 && file.checksum.equals(record.checksum, ignoreCase = true))
            return publish(record, file)
        if (record.sourceKind == "SAF" && !safSource.published(record, file))
            return ResumableResult.Failed(FailureReason.HTTP_409, SafUploadSource.PUBLICATION_CONFLICT)
        return ResumableResult.Complete(file)
    }

    private suspend fun terminalPublication(record: UploadSessionRecord, state: String, error: String? = null): ResumableResult {
        if (record.sourceKind == "MANUAL" && ::manualJobs.isInitialized) {
            val job = manualJobs.get(record.sourceId)
            if (job?.sessionRequestId != record.clientRequestId) {
                sessions.delete(record.clientRequestId)
                return ResumableResult.Progress
            }
            if (state == "EXPIRED" && !record.cancelPending && job.status == ManualUploadJob.RUNNING)
                manualJobs.restartExpired(job.id, record.clientRequestId, UUID.randomUUID().toString())
            else if (state == "FAILED" && job.status == ManualUploadJob.RUNNING) {
                manualJobs.failIfActive(job.id, error ?: "UPLOAD_FAILED")
                manualJobs.finishSession(job.id, record.clientRequestId, false)
            } else manualJobs.finishSession(job.id, record.clientRequestId, false)
        } else if (state == "FAILED") {
            // Терминальную ошибку разбирает прежняя очередь: Q-02 Camera и сверка назначения SAF.
            // UUID сохраняется; следующий прогон прочитает ошибку, а не повторит принятые байты.
            sessions.schedulePoll(record.clientRequestId, PublicationState.TRANSFERRING, null)
            return ResumableResult.Failed(FailureReason.HTTP_409, error)
        } else sessions.delete(record.clientRequestId)
        return ResumableResult.Progress
    }

    /** 404 сессии не разрешает повтор байтов. Сверяем назначение по правилам исходной очереди. */
    private suspend fun reconcilePublication(record: UploadSessionRecord, budget: WorkBudget,
                                             retryAbsent: Boolean = false): ResumableResult {
        val candidates = mutableListOf<FileItemDto>()
        var page = 0
        while (!budget.isExhausted()) {
            val listing = if (record.sourceKind == "MANUAL") {
                val result = manualRemote.files(record.folderId, page++)
                (result as? ru.tbcarus.photo_cloud_client.transfer.RemoteResult.Success)?.value
            } else {
                val result = backupRemote.files(record.folderId, page++)
                (result as? ru.tbcarus.photo_cloud_client.backup.BackupResult.Ok)?.value
            } ?: return retryPublication(record)
            if (accounts.current() != BackupAccount(record.serverUrl, record.accountId)) return ResumableResult.Retry
            candidates += listing.items.orEmpty().filter { it.deletedAt == null && it.folderId == record.folderId &&
                if (record.sourceKind == "CAMERA") it.checksum.equals(record.checksum, ignoreCase = true)
                else it.originalFilename.equals(record.originalFilename, ignoreCase = true) }
            if (listing.hasNext) continue
            val match = candidates.firstOrNull { (it.id ?: 0) > 0 && it.size == record.size &&
                it.checksum.equals(record.checksum, ignoreCase = true) &&
                (record.sourceKind != "SAF" || it.originalFilename == record.originalFilename) }
            if (match != null && (record.sourceKind == "CAMERA" || candidates.size == 1)) {
                val result = publish(record, match)
                if (result is ResumableResult.Complete && ::publicationReceipt.isInitialized) publicationReceipt.wake(record, true)
                return result
            }
            val folderConflict = if (record.sourceKind == "CAMERA") false else if (record.sourceKind == "MANUAL") {
                val result = manualRemote.children(record.folderId)
                val children = (result as? ru.tbcarus.photo_cloud_client.transfer.RemoteResult.Success)?.value
                    ?: return retryPublication(record)
                children.any { it.name.equals(record.originalFilename, ignoreCase = true) }
            } else {
                val result = backupRemote.children(record.folderId)
                val children = (result as? ru.tbcarus.photo_cloud_client.backup.BackupResult.Ok)?.value
                    ?: return retryPublication(record)
                children.any { it.name.equals(record.originalFilename, ignoreCase = true) }
            }
            if (accounts.current() != BackupAccount(record.serverUrl, record.accountId)) return ResumableResult.Retry
            // Повтор — отдельное явное действие: сначала полный просмотр, только затем проверка версии источника.
            if (retryAbsent && candidates.isEmpty() && !folderConflict) {
                val bytes = when (record.sourceKind) {
                    "CAMERA" -> source
                    "SAF" -> safSource
                    "MANUAL" -> manualSource
                    else -> return ResumableResult.Retry
                }
                if (bytes.currentState(record) != CameraSourceState.Current) return ResumableResult.SourceChanged
                if (::publicationReceipt.isInitialized && publicationReceipt.requeue(record)) {
                    publicationReceipt.wake(record, false)
                    return ResumableResult.Progress
                }
                return ResumableResult.Retry
            }
            val detail = if (candidates.isNotEmpty() || folderConflict) "PUBLICATION_DESTINATION_CONFLICT: Конфликт содержимого"
                else "PUBLICATION_NOT_FOUND: Результат загрузки неизвестен"
            if (::publicationReceipt.isInitialized) publicationReceipt.unresolved(record, detail)
            else sessions.deferPoll(record.clientRequestId, PublicationState.DEFERRED)
            if (record.activePublication && ::publicationReceipt.isInitialized) publicationReceipt.wake(record, false)
            return ResumableResult.Waiting(0)
        }
        return retryPublication(record)
    }

    /** Явный повтор никогда не активирует отложенное ожидание и не отправляет байты из UI. */
    suspend fun retryUnresolved(requestId: String): ResumableResult = UploadSessionLocks.withSession(requestId) {
        val record = sessions.get(requestId) ?: return@withSession ResumableResult.Progress
        if (!record.reconciliationDeferred || accounts.current() != BackupAccount(record.serverUrl, record.accountId))
            return@withSession ResumableResult.Retry
        try {
            reconcilePublication(record, WorkBudget(SyncClock.SYSTEM), retryAbsent = true)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { ResumableResult.Retry }
    }

    suspend fun awaitingPublication(kind: String, sourceId: String? = null, backupSource: String? = null): Boolean {
        val account = accounts.current() ?: return false
        return sessions.forAccount(account.serverUrl, account.accountId).any {
            it.sourceKind == kind && (sourceId == null || it.sourceId == sourceId) &&
                (backupSource == null || it.backupSource == backupSource) && it.publicationOwned
        }
    }

    private suspend fun finishManual(record: UploadSessionRecord, file: FileItemDto?): ResumableResult {
        if (!::manualJobs.isInitialized) return ResumableResult.Retry
        if (file != null && ((file.id ?: 0) <= 0 || !file.checksum.equals(record.checksum, ignoreCase = true)))
            return ResumableResult.Retry
        if (file != null && ::publicationReceipt.isInitialized) return publish(record, file)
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

    suspend fun cancelManual(requestId: String, budget: WorkBudget = WorkBudget.UNLIMITED): ResumableResult =
        UploadSessionLocks.withSession(requestId) { cancelManualLocked(requestId, budget) }

    private suspend fun cancelManualLocked(requestId: String, budget: WorkBudget): ResumableResult {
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
            if (record.publicationOwned) return handoff(record)
            while (true) {
                currentCoroutineContext().ensureActive()
                if (budget.isExhausted()) return ResumableResult.Waiting(0)
                val id = record.serverSessionId ?: run {
                    val created = manualService(account).create(record.createRequest()).await()
                    if (!created.isSuccessful) return ResumableResult.Retry
                    val state = created.body()?.valid(record.size) ?: return ResumableResult.Retry
                    sessions.rememberServerId(requestId, state.id!!)
                    if (state.state == "COMPLETED") return state.result?.let {
                        finishManual(record.copy(serverSessionId = state.id), it)
                    } ?: ResumableResult.Retry
                    if (state.state == "FINALIZING") return handoff(record.copy(serverSessionId = state.id))
                    state.id!!
                }
                sessions.rememberServerId(requestId, id)
                record = record.copy(serverSessionId = id)
                val response = manualService(account).cancel(id).await()
                if (response.isSuccessful) {
                    return finishManual(record, null)
                }
                if (response.code() == 404 && record.confirmedOffset == record.size)
                    return handoff(record.copy(serverSessionId = id))
                if (response.code() != 409) return ResumableResult.Retry
                val state = manualService(account).get(id).await()
                if (state.code() == 404) return handoff(record.copy(serverSessionId = id))
                if (!state.isSuccessful || state.body()?.valid(record.size)?.id != id) return ResumableResult.Retry
                when (state.body()?.state) {
                    "COMPLETED" -> return state.body()?.result?.let { finishManual(record, it) } ?: ResumableResult.Retry
                    "CANCELLED", "EXPIRED", "FAILED" -> return finishManual(record, null)
                    "FINALIZING" -> return handoff(record.copy(serverSessionId = id))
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
        reconcileDeferred("CAMERA", budget)
        for (record in sessions.forAccount(account.serverUrl, account.accountId).filter { it.sourceKind == "CAMERA" }) {
            if (record.publicationOwned) { recoverPublication(); continue }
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
        records.firstOrNull { it.publicationOwned }?.let { return handoff(it) }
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
            if (record.publicationOwned) { recoverPublication(); continue }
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
        records.firstOrNull { it.publicationOwned }?.let { return handoff(it) }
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
                                 isPaused: suspend () -> Boolean, onOffset: suspend (Long) -> Unit = {}): ResumableResult =
        UploadSessionLocks.withSession(initial.clientRequestId) {
            transferLocked(initial, account, bytes, budget, isPaused, onOffset)
        }

    private suspend fun transferLocked(initial: UploadSessionRecord, account: BackupAccount, bytes: UploadByteSource,
                                       budget: WorkBudget, isPaused: suspend () -> Boolean,
                                       onOffset: suspend (Long) -> Unit): ResumableResult {
        var record = sessions.get(initial.clientRequestId) ?: return ResumableResult.Progress
        var admitted = record.sourceKind == "MANUAL" || record.activePublication
        var lastConflictOffset: Long? = null
        fun pending() = ResumableResult.Retry
        while (true) {
            currentCoroutineContext().ensureActive()
            if (record.publicationOwned) return handoff(record)
            if (budget.isExhausted()) return ResumableResult.Progress
            when (bytes.currentState(record)) {
                CameraSourceState.Missing, CameraSourceState.Changed -> {
                    if (record.sourceKind == "MANUAL" && ::manualJobs.isInitialized)
                        manualJobs.failIfActive(record.sourceId, "Исходный файл изменился или недоступен")
                    sessions.requestCancel(record.clientRequestId)
                    return if (cancelLocked(record, account, budget)) ResumableResult.SourceChanged else pending()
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
                    return if (record.confirmedOffset == record.size) handoff(record) else pending()
                }
                if (!response.isSuccessful) {
                    val result = failure(response)
                    if (result is ResumableResult.Failed) sessions.requestCancel(record.clientRequestId)
                    return if (result == ResumableResult.Retry) pending() else result
                }
                val dto = response.body()?.valid(record.size) ?: return pending()
                if (record.serverSessionId != null && dto.id != record.serverSessionId) return pending()
                dto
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
                    return completed(record, remote.result)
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
                    return handoff(record)
                }
                "UPLOADING" -> Unit
                else -> return pending()
            }
            val offset = remote.confirmedOffset!!
            currentCoroutineContext().ensureActive()
            if (budget.isExhausted()) return ResumableResult.Progress
            // Q-01 и общая пауза запрещают следующий файл; начатый файл заканчивается.
            if (record.sourceKind != "CAMERA" && isPaused()) return ResumableResult.Progress
            if (offset == record.size) {
                // Записываем неоднозначный исход ДО complete: остановка на любом await сохраняет UUID.
                handoff(record)
                try {
                    val response = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).complete(remote.id!!).await()
                    if (!response.isSuccessful) {
                        val result = failure(response)
                        return if (result == ResumableResult.Retry) pending() else result
                    }
                    val terminal = response.body()?.valid(record.size)
                    if (terminal?.state == "COMPLETED") {
                        return completed(record, terminal.result)
                    }
                    if (terminal?.state in setOf("FAILED", "EXPIRED", "CANCELLED"))
                        return terminalPublication(record, terminal!!.state!!, terminal.error)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return ResumableResult.Waiting(0)
                }
                return ResumableResult.Waiting(0)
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

    private suspend fun cancel(record: UploadSessionRecord, account: BackupAccount, budget: WorkBudget = WorkBudget.UNLIMITED): Boolean =
        UploadSessionLocks.withSession(record.clientRequestId) {
            val current = sessions.get(record.clientRequestId) ?: return@withSession true
            cancelLocked(current, account, budget)
        }

    private suspend fun cancelLocked(initial: UploadSessionRecord, account: BackupAccount, budget: WorkBudget = WorkBudget.UNLIMITED): Boolean {
        var record = initial
        if (record.publicationOwned) { handoff(record); return false }
        if (record.sourceKind == "MANUAL") return when (cancelManualLocked(record.clientRequestId, budget)) {
            is ResumableResult.Complete, ResumableResult.Progress -> true
            else -> false
        }
        return try {
            val id = record.serverSessionId ?: run {
                val response = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).create(record.createRequest()).await()
                if (!response.isSuccessful) return false
                val remote = response.body()?.valid(record.size) ?: return false
                sessions.rememberServerId(record.clientRequestId, remote.id!!)
                remote.id!!
            }
            record = record.copy(serverSessionId = id)
            val response = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).cancel(id).await()
            val completed = if (response.code() == 409) {
                val state = (if (record.sourceKind == "MANUAL") manualService(account) else service(account)).get(id).await()
                if (state.code() == 404) { handoff(record); return false }
                if (!state.isSuccessful || state.body()?.valid(record.size)?.id != id) return false
                if (record.sourceKind == "SAF" && state.isSuccessful) {
                    when (state.body()?.state) {
                        "COMPLETED" -> return state.body()?.result?.let { safSource.published(record, it) } ?: false
                        "FAILED", "CANCELLED", "EXPIRED" -> { sessions.delete(record.clientRequestId); return true }
                        "FINALIZING" -> { handoff(record.copy(serverSessionId = id)); return false }
                        else -> return false
                    }
                }
                if (state.isSuccessful && state.body()?.state == "FINALIZING") {
                    handoff(record.copy(serverSessionId = id)); return false
                }
                if (state.isSuccessful && state.body()?.state == "COMPLETED")
                    return completed(record, state.body()?.result) is ResumableResult.Complete
                false
            } else false
            if (response.code() == 404 && record.confirmedOffset == record.size) {
                handoff(record.copy(serverSessionId = id)); return false
            }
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
