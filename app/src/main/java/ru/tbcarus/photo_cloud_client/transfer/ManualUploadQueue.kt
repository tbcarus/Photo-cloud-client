package ru.tbcarus.photo_cloud_client.transfer

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.media.ResumableResult
import ru.tbcarus.photo_cloud_client.media.ResumableUpload
import ru.tbcarus.photo_cloud_client.media.SyncConfig
import ru.tbcarus.photo_cloud_client.media.UploadSizeClass
import ru.tbcarus.photo_cloud_client.media.publicationOwned
import ru.tbcarus.photo_cloud_client.media.reconciliationDeferred
import ru.tbcarus.photo_cloud_client.media.WorkBudget
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ManualQueueRun {
    data object Done : ManualQueueRun
    data object Retry : ManualQueueRun
    data object AwaitingPublication : ManualQueueRun
    data class Continue(val delayMs: Long = 0) : ManualQueueRun
}

/** FIFO ручных файлов. Room хранит задания, upload_sessions — протокол больших файлов. */
@Singleton
class ManualUploadQueue @Inject constructor(
    private val dao: ManualUploadDao,
    private val accounts: BackupAccountProvider,
    private val documents: LocalDocuments,
    private val remote: TransferRemote,
    private val resumable: ResumableUpload,
    private val scheduler: ManualUploadScheduler,
    private val folders: FolderUploadDao? = null,
    private val backupSources: ru.tbcarus.photo_cloud_client.backup.BackupSourceDao? = null
) {
    @Inject @JvmField var transferControl: TransferControl = TransferControl()
    /** Ручная заявка получает обычный ход Library независимо от размера. */
    @Inject lateinit var admission: ru.tbcarus.photo_cloud_client.media.UploadAdmission
    private val mutex = Mutex()
    private val enqueueMutex = Mutex()
    private var continuationDelay: Long? = null
    private var publicationWaiting = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ViewModel удерживает выбор до отмены или сохранения заданий в Room.
    private val selections = mutableMapOf<String, List<String>>()

    suspend fun select(owner: String, uris: List<Uri>) = withContext(kotlinx.coroutines.NonCancellable) { transferControl.permissions {
        // Старый выбор освобождается только после регистрации нового потребителя.
        val previous = selections.put(owner, uris.map(Uri::toString)).orEmpty()
        uris.forEach { try { documents.persistRead(it) } catch (_: Exception) { } }
        releaseUnused(previous)
    } }

    suspend fun releaseSelection(owner: String) = withContext(kotlinx.coroutines.NonCancellable) { transferControl.permissions {
        releaseUnused(selections.remove(owner).orEmpty())
    } }

    fun releaseSelectionInBackground(owner: String) {
        scope.launch { releaseSelection(owner) }
    }

    fun enqueueInBackground(destination: UploadDestination, uris: List<Uri>) {
        scope.launch {
            try { enqueue(destination, uris) }
            catch (e: Exception) { Log.e("ManualUploadQueue", "Не удалось сохранить ручные задания", e) }
        }
    }

    fun observe(): Flow<List<ManualUploadJob>> = combine(dao.observeAll(), accounts.observe()) { jobs, account ->
        jobs.filter { it.serverUrl == account?.serverUrl && it.accountId == account.accountId }
    }

    fun observeTransfers(): Flow<List<TransferOperation>> = combine(
        dao.observeAll(), folders?.observeAll() ?: kotlinx.coroutines.flow.flowOf(emptyList()), accounts.observe()
    ) { jobs, _, account ->
        if (account == null) emptyList() else {
            val snapshot = folders?.presentation(account.serverUrl, account.accountId)
            transferOperations(snapshot?.first ?: jobs, snapshot?.second.orEmpty(), TransferState.Idle, account)
        }
    }

    fun observeOperations(): Flow<List<ManualUploadOperation>> = combine(dao.observeAll(), accounts.observe()) { jobs, account ->
        manualUploadOperations(jobs, account)
    }

    /** Один вызов — одна операция; UUID создаётся до формирования файловых заданий. */
    suspend fun enqueue(destination: UploadDestination, uris: List<Uri>, expectedAccount: BackupAccount? = null) =
        enqueue(uris.map { ManualUploadInput(it, destination) }, expectedAccount)

    /** Индивидуальные назначения позволяют поставить дерево одной операцией без другой очереди. */
    suspend fun enqueue(files: List<ManualUploadInput>, expectedAccount: BackupAccount? = null,
                        operationId: UUID = UUID.randomUUID()) = withContext(Dispatchers.IO) {
        transferControl.run { transferControl.permissions { enqueueMutex.withLock { persist(files, expectedAccount, operationId) } } }
    }

    private suspend fun persist(files: List<ManualUploadInput>, expectedAccount: BackupAccount?, operationId: UUID) {
        val account = checkNotNull(accounts.current()) { "Войдите в аккаунт для загрузки" }
        check(expectedAccount == null || account == expectedAccount) { "Аккаунт изменился. Повторите выбор файлов." }
        val firstOrder = maxOf(System.currentTimeMillis(), (dao.latestCreatedAt() ?: 0L) + 1L)
        val jobs = files.mapIndexed { index, input ->
            val uri = input.uri
            val destination = input.destination
            val permission = try { documents.persistRead(uri); null } catch (e: Exception) { "Нет постоянного доступа к файлу" }
            val file = documents.describe(uri)
            ManualUploadJob(
                id = UUID.randomUUID().toString(), serverUrl = account.serverUrl, accountId = account.accountId,
                uri = uri.toString(), name = file.name ?: uri.lastPathSegment ?: "?", size = file.size,
                mimeType = file.mimeType, lastModified = documents.lastModified(uri),
                folderId = destination.folderId, isRoot = destination.isRoot,
                operationId = operationId.toString(), destinationName = destination.name, destinationPath = destination.path.toList(),
                status = if (permission == null && file.name != null) ManualUploadJob.QUEUED else ManualUploadJob.FAILED,
                error = permission ?: if (file.name == null) TransferManager.NO_NAME else null,
                createdAt = firstOrder + index
            )
        }
        dao.insert(jobs)
        scheduler.enqueue()
    }

    internal suspend fun enqueuePrepared(preparation: FolderUploadPreparation, jobs: List<ManualUploadJob>): Boolean =
        enqueueMutex.withLock {
            val account = accounts.current()
            check(account?.serverUrl == preparation.serverUrl && account.accountId == preparation.accountId) { "Аккаунт изменился" }
            val first = maxOf(System.currentTimeMillis(), (dao.latestCreatedAt() ?: 0L) + 1L)
            checkNotNull(folders).handoff(preparation.operationId, jobs.mapIndexed { index, job -> job.copy(createdAt = first + index) })
        }

    suspend fun cancelOperation(id: String) {
        val account = accounts.current() ?: return
        dao.operation(account.serverUrl, account.accountId, id).forEach { cancel(it.id) }
    }

    suspend fun cancel(id: String) {
        if (!owned(id)) return
        if (dao.cancelUnstarted(id) > 0) return
        if (dao.requestCancel(id) > 0) scheduler.enqueue()
    }

    private suspend fun owned(id: String): Boolean {
        val account = accounts.current() ?: return false
        val job = dao.get(id) ?: return false
        return job.serverUrl == account.serverUrl && job.accountId == account.accountId
    }

    suspend fun retry(id: String) {
        if (!owned(id)) return
        val job = dao.get(id) ?: return
        if (job.sessionRequestId?.let { resumable.manualRecord(it) }?.reconciliationDeferred == true) {
            resumable.retryUnresolved(job.sessionRequestId)
            return
        }
        if (dao.retry(id) > 0) scheduler.enqueue()
    }

    suspend fun dismiss(id: String) = transferControl.permissions { enqueueMutex.withLock {
        val account = accounts.current() ?: return@withLock
        val job = dao.get(id) ?: return@withLock
        if (job.serverUrl != account.serverUrl || job.accountId != account.accountId) return@withLock
        if (job.status == ManualUploadJob.FAILED) {
            if (dao.dismissFailed(id) > 0) releaseUnused(listOf(job.uri))
        } else clearOperation(account, job.operationId)
    } }

    suspend fun dismissOperation(operationId: String) = transferControl.permissions { enqueueMutex.withLock {
        val account = accounts.current() ?: return@withLock
        clearOperation(account, operationId)
    } }

    suspend fun dismissCompletedOperations() = transferControl.permissions { enqueueMutex.withLock {
        val account = accounts.current() ?: return@withLock
        val ids = dao.operationIds(account.serverUrl, account.accountId) +
            folders?.list(account.serverUrl, account.accountId).orEmpty().map { it.operationId }
        ids.distinct().forEach { clearOperation(account, it) }
    } }

    private suspend fun clearOperation(account: BackupAccount, id: String) {
        val uris = if (folders?.get(id) != null) folders.clearFinished(id, account.serverUrl, account.accountId)
            else dao.dismissCompletedOperation(account.serverUrl, account.accountId, id).map { it.uri }
        releaseUnused(uris)
    }

    // Вызывающий удерживает TransferControl.permissions до конца проверки и отзыва.
    internal suspend fun releaseUnused(uris: List<String>) {
        if (uris.isEmpty()) return
        // Записи folder_upload_entries принадлежат подготовке по FK: её treeUri удерживает весь журнал.
        val consumers = dao.allUris() + folders?.allUris().orEmpty() + backupSources?.allTreeUris().orEmpty() +
            selections.values.flatten() // Незавершённые диалоги всех экранов.
        uris.map { raw ->
            val uri = Uri.parse(raw)
            if (android.provider.DocumentsContract.isTreeUri(uri)) treePermissionUri(uri) else uri
        }.distinct().forEach { uri ->
            val tree = android.provider.DocumentsContract.isTreeUri(uri)
            // Без реестров всех потребителей дерево безопаснее сохранить.
            if (tree && (folders == null || backupSources == null)) return@forEach
            if (consumers.none { usesPermission(uri, Uri.parse(it)) }) {
                try { if (tree) documents.releaseTreeRead(uri) else documents.releaseRead(uri) } catch (_: Exception) { }
            }
        }
    }

    suspend fun run(budget: WorkBudget): Boolean = runDetailed(budget) != ManualQueueRun.Done

    suspend fun continueRun(delayMs: Long) = scheduler.continueRun(delayMs)

    /** Только доступные задания: ожидание публикации само по себе не запускает цикл Workers. */
    suspend fun hasRunnableFiles(): Boolean {
        val account = accounts.current() ?: return false
        return dao.next(account.serverUrl, account.accountId) != null
    }

    suspend fun runDetailed(budget: WorkBudget): ManualQueueRun = mutex.withLock {
        continuationDelay = null
        publicationWaiting = false
        resumable.recoverPublication()
        resumable.reconcileDeferred("MANUAL", budget)
        val account = accounts.current() ?: return@withLock ManualQueueRun.Done
        coroutineScope {
            val parent = currentCoroutineContext()
            val watcher = launch {
                accounts.observe().collect { if (it != account) parent.cancel() }
            }
            try {
                if (!resumable.cleanupManual(account, budget)) return@coroutineScope ManualQueueRun.Retry
                var processed = 0
                while (!budget.isExhausted()) {
                    val job = dao.next(account.serverUrl, account.accountId) ?: return@coroutineScope ManualQueueRun.Done
                    if (accounts.current() != account) return@coroutineScope ManualQueueRun.Done
                    continuationDelay = null
                    if (process(job, account, budget)) {
                        if (dao.next(account.serverUrl, account.accountId) == null) return@coroutineScope ManualQueueRun.Done
                        if (publicationWaiting) return@coroutineScope ManualQueueRun.AwaitingPublication
                        return@coroutineScope continuationDelay?.let { ManualQueueRun.Continue(it) } ?: ManualQueueRun.Retry
                    }
                    if (++processed >= 20) break
                }
                if (dao.next(account.serverUrl, account.accountId) != null) ManualQueueRun.Continue() else ManualQueueRun.Done
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun process(job: ManualUploadJob, account: BackupAccount, budget: WorkBudget): Boolean {
        if (job.sessionRequestId?.let { resumable.manualRecord(it) }?.publicationOwned == true) {
            if (job.status == ManualUploadJob.CANCEL_PENDING) resumable.requestManualCancel(job.sessionRequestId)
            publicationWaiting = true
            resumable.recoverPublication()
            return true
        }
        if (job.status == ManualUploadJob.CANCEL_PENDING) return cancelPending(job, budget)
        if (job.status == ManualUploadJob.RETRY_PENDING) {
            val requestId = job.sessionRequestId
            if (requestId != null) {
                when (val result = resumable.cancelManual(requestId, budget)) {
                    is ResumableResult.Complete -> { dao.setStatus(job.id, ManualUploadJob.COMPLETED); return false }
                    ResumableResult.Progress -> Unit
                    is ResumableResult.Waiting -> {
                        publicationWaiting = true
                        return true
                    }
                    else -> return true
                }
            }
            val uri = Uri.parse(job.uri)
            if (!documents.hasBackgroundRead(uri)) return fail(job, "Нет постоянного доступа к файлу")
            val current = documents.describe(uri)
            if (current.problem != null || current.name == null) return fail(job, "Исходный файл недоступен")
            dao.retryReady(job.id, current.name, current.size, current.mimeType, documents.lastModified(uri))
            return false
        }
        if (job.status == ManualUploadJob.UNCERTAIN) return reconcileMultipart(job, cancel = false)
        val sizeClass = job.size?.let(SyncConfig::uploadSizeClass) ?: UploadSizeClass.UNKNOWN
        when (sizeClass) {
            UploadSizeClass.UNKNOWN -> return fail(job, "Размер файла неизвестен (SIZE_UNKNOWN)")
            UploadSizeClass.TOO_LARGE -> return fail(job, "Файл больше 20 ГиБ (FILE_TOO_LARGE)")
            else -> Unit
        }
        libraryNameProblem(job.name)?.let { return fail(job, it) }
        if (job.isRoot && isReservedRootName(job.name)) return fail(job, TransferManager.RESERVED_NAME)
        val uri = Uri.parse(job.uri)
        if (!documents.hasBackgroundRead(uri)) return fail(job, "Нет постоянного доступа к файлу")
        val current = documents.describe(uri)
        if (current.problem != null) return fail(job, "Исходный файл недоступен или удалён")
        if (current.size != job.size || current.name != job.name ||
            (job.lastModified != null && documents.lastModified(uri)?.let { it != job.lastModified } == true)) {
            return fail(job, "Исходный файл изменился")
        }
        if (job.checksum == null) {
            if (dao.markVerifying(job.id) == 0) return false
            val checksum = try { hash(uri, budget) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { return fail(job, "Не удалось прочитать исходный файл") }
            if (checksum == null) {
                dao.resetVerifying(job.id)
                continuationDelay = 0
                return true
            }
            if (dao.setChecksum(job.id, checksum) == 0) return false
        }
        val ready = dao.get(job.id) ?: return false
        if (ready.status == ManualUploadJob.CANCEL_PENDING) return cancelPending(ready, budget)
        if (ready.sessionRequestId == null) {
            val matches = findByName(ready) ?: return true
            if (dao.get(ready.id)?.status == ManualUploadJob.FAILED) return false
            val existing = matches.firstOrNull()
            if (existing != null) {
                if (existing.checksum.equals(ready.checksum, ignoreCase = true) && existing.size == ready.size) {
                    dao.setStatus(ready.id, ManualUploadJob.COMPLETED)
                    return false
                }
                return fail(ready, TransferManager.CONTENT_CONFLICT)
            }
        }
        // Подготовка имени, checksum и назначения не удерживает общий канал.
        val lease = if (::admission.isInitialized) admission.acquire(ru.tbcarus.photo_cloud_client.media.UploadQueue.LIBRARY, budget) {
            accounts.current() == account && dao.get(ready.id)?.status in
                setOf(ManualUploadJob.QUEUED, ManualUploadJob.RUNNING)
        } ?: run {
            if (budget.isExhausted()) continuationDelay = 0 else publicationWaiting = true
            return true
        } else null
        try {
        if (ready.status == ManualUploadJob.QUEUED && dao.markRunning(ready.id) == 0) return false
        if (ready.status != ManualUploadJob.QUEUED && ready.status != ManualUploadJob.RUNNING) return false
        return if (sizeClass == UploadSizeClass.MULTIPART) multipart(ready) else large(ready, budget)
        } finally { lease?.release() }
    }

    private suspend fun hash(uri: Uri, budget: WorkBudget): String? = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        documents.open(uri).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                if (budget.isExhausted()) return@withContext null
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun large(job: ManualUploadJob, budget: WorkBudget): Boolean {
        var current = dao.get(job.id) ?: return false
        if (current.sessionRequestId == null) {
            val id = UUID.randomUUID().toString()
            if (dao.setSessionRequestId(job.id, id) == 0) return false
            current = current.copy(sessionRequestId = id)
        }
        val result = resumable.manual(current, budget,
            cancelled = { dao.get(job.id)?.status == ManualUploadJob.CANCEL_PENDING },
            onOffset = { dao.setOffset(job.id, it) })
        return when (result) {
            is ResumableResult.Complete -> {
                if (result.file.checksum.equals(job.checksum, ignoreCase = true) && (result.file.id ?: 0L) > 0) {
                    !dao.finishSession(job.id, current.sessionRequestId!!, completed = true)
                } else fail(job, "Контрольная сумма ответа Server не совпадает")
            }
            ResumableResult.Progress -> {
                if (dao.get(job.id)?.status == ManualUploadJob.CANCEL_PENDING) cancelPending(current, budget)
                else { continuationDelay = 0; true }
            }
            is ResumableResult.Waiting -> {
                // UUID остаётся за PublicationWorker; DAO выбирает следующий независимый файл.
                false
            }
            ResumableResult.Retry -> {
                true
            }
            ResumableResult.SourceChanged -> fail(job, "Исходный файл изменился или недоступен")
            ResumableResult.ChecksumMismatch -> fail(job, "Контрольная сумма файла изменилась")
            is ResumableResult.Failed -> fail(job, "Server отклонил файл: ${result.reason}")
            ResumableResult.ManagedTree -> fail(job, "Папка управляется автоматическим резервированием")
        }
    }

    private suspend fun multipart(job: ManualUploadJob): Boolean {
        val body = UploadRequestBody({ documents.open(Uri.parse(job.uri)) }, job.mimeType,
            SyncConfig.MULTIPART_MAX_BYTES) { }
        val result = remote.upload(job.folderId, job.name, body)
        return when (result) {
            is RemoteResult.Success -> {
                if ((result.value.id ?: 0L) > 0 && result.value.checksum.equals(job.checksum, ignoreCase = true)) {
                    dao.setStatus(job.id, ManualUploadJob.COMPLETED)
                    false
                } else fail(job, "Некорректная квитанция Server")
            }
            is RemoteResult.NetworkError -> {
                if (result.cause is LocalSourceException || result.cause is UploadTooLargeException) {
                    return fail(job, if (result.cause is UploadTooLargeException) "Файл превысил лимит 50 МиБ" else "Не удалось прочитать исходный файл")
                }
                // Ответ мог потеряться после публикации: повтор только после сверки папки по имени.
                dao.markUncertain(job.id)
                true
            }
            is RemoteResult.HttpError -> when (result.code) {
                400, 409, 413 -> fail(job, "Server отклонил файл: ${result.message}")
                401, 403, 404 -> fail(job, "Server отклонил файл: ${result.message}")
                else -> { dao.markUncertain(job.id); true }
            }
        }
    }

    /** null с внешнего метода означает сетевую ошибку; внутренний nullable — файл отсутствует. */
    private suspend fun findByName(job: ManualUploadJob): List<ru.tbcarus.photo_cloud_client.api.models.FileItemDto>? {
        when (val folders = remote.children(job.folderId)) {
            is RemoteResult.NetworkError -> return null
            is RemoteResult.HttpError -> {
                if (folders.code == 404) { fail(job, TransferManager.DESTINATION_GONE); return emptyList() }
                return null
            }
            is RemoteResult.Success -> {
                if (folders.value.any { it.name.equals(job.name, ignoreCase = true) }) {
                    fail(job, TransferManager.NAME_TAKEN_BY_FOLDER)
                    return emptyList()
                }
            }
        }
        var page = 0
        val found = ArrayList<ru.tbcarus.photo_cloud_client.api.models.FileItemDto>()
        while (true) {
            when (val result = remote.files(job.folderId, page++)) {
                is RemoteResult.NetworkError -> return null
                is RemoteResult.HttpError -> return null
                is RemoteResult.Success -> {
                    found += result.value.items.orEmpty().filter {
                        it.originalFilename?.lowercase(Locale.ROOT) == job.name.lowercase(Locale.ROOT)
                    }
                    if (!result.value.hasNext) return found
                }
            }
        }
    }

    private suspend fun reconcileMultipart(job: ManualUploadJob, cancel: Boolean): Boolean {
        val matches = findByName(job) ?: return true
        if (matches.any { it.checksum.equals(job.checksum, ignoreCase = true) && it.size == job.size }) {
            dao.setStatus(job.id, ManualUploadJob.COMPLETED)
            return false
        }
        if (cancel) {
            dao.setStatus(job.id, ManualUploadJob.CANCELLED)
            return false
        }
        if (matches.isNotEmpty()) return fail(job, TransferManager.CONTENT_CONFLICT)
        dao.resetForRetry(job.id)
        return true
    }

    private suspend fun cancelPending(job: ManualUploadJob, budget: WorkBudget): Boolean {
        val requestId = job.sessionRequestId
        if (requestId == null) return reconcileMultipart(job, cancel = true)
        return when (val result = resumable.cancelManual(requestId, budget)) {
            is ResumableResult.Complete -> {
                dao.setStatus(job.id, ManualUploadJob.COMPLETED)
                false
            }
            ResumableResult.Progress -> { dao.setStatus(job.id, ManualUploadJob.CANCELLED); false }
            is ResumableResult.Waiting -> { publicationWaiting = true; true }
            else -> true
        }
    }

    private suspend fun fail(job: ManualUploadJob, reason: String): Boolean {
        job.sessionRequestId?.let { resumable.requestManualCancel(it) }
        dao.failIfActive(job.id, reason)
        return false
    }
}
