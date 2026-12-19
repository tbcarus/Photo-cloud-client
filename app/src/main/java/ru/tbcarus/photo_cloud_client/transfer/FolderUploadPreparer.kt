package ru.tbcarus.photo_cloud_client.transfer

import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.media.WorkBudget
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Подготавливает только структуру и метаданные; байты читает ManualUploadQueue. */
@Singleton
class FolderUploadPreparer @Inject constructor(
    private val dao: FolderUploadDao,
    private val accounts: BackupAccountProvider,
    private val documents: LocalDocuments,
    private val remote: TransferRemote,
    private val queue: ManualUploadQueue,
    private val scheduler: ManualUploadScheduler,
    private val control: TransferControl
) {
    private val mutex = Mutex()

    fun observe() = combine(dao.observeAll(), accounts.observe()) { rows, account ->
        rows.filter { it.serverUrl == account?.serverUrl && it.accountId == account.accountId }
    }

    suspend fun enqueue(destination: UploadDestination, uri: Uri, expectedAccount: BackupAccount? = null): String = withContext(Dispatchers.IO) {
        control.run { control.permissions {
            val account = checkNotNull(accounts.current()) { "Войдите в аккаунт для загрузки" }
            check(expectedAccount == null || account == expectedAccount) { "Аккаунт изменился. Повторите выбор папки." }
            val id = UUID.randomUUID().toString()
            val error = try { documents.persistRead(uri); null }
                catch (_: Exception) { "Нет постоянного доступа к папке" }
            val name = documents.treeName(uri)
            check(accounts.current() == account) { "Аккаунт изменился" }
            dao.insert(FolderUploadPreparation(id, account.serverUrl, account.accountId, uri.toString(),
                name ?: "?", destination.folderId, destination.isRoot, destination.name, destination.path.toList(),
                state = if (error == null && name != null) FolderUploadPreparation.QUEUED else FolderUploadPreparation.FAILED,
                error = error ?: if (name == null) TransferManager.NO_NAME else null))
            scheduler.resume()
            id
        } }
    }

    suspend fun cancel(id: String) {
        owned(id) ?: return
        if (dao.cancel(id) == 0) {
            // После атомарной передачи отменяются обычные файловые задания.
            queue.cancelOperation(id)
        }
    }

    suspend fun retry(id: String) = mutex.withLock {
        if (owned(id) != null && dao.retry(id) > 0) scheduler.resume()
    }

    private suspend fun owned(id: String): FolderUploadPreparation? {
        val account = accounts.current() ?: return null
        return dao.get(id)?.takeIf { it.serverUrl == account.serverUrl && it.accountId == account.accountId }
    }

    /** PREPARING после гибели процесса безопасно начинается заново. */
    suspend fun run(budget: WorkBudget): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            control.run {
                val account = accounts.current() ?: return@run false
                coroutineScope {
                    val running = currentCoroutineContext()
                    val watcher = launch { accounts.observe().collect { if (it != account) running.cancel() } }
                    try {
                        while (!budget.isExhausted()) {
                            val row = dao.next(account.serverUrl, account.accountId) ?: return@coroutineScope false
                            if (dao.activeState(row.operationId, FolderUploadPreparation.PREPARING) == 0) continue
                            if (prepareCancellable(row, account, budget)) return@coroutineScope true
                        }
                        dao.next(account.serverUrl, account.accountId) != null
                    } finally { watcher.cancel() }
                }
            }
        }
    }

    private class PreparationCancelled : CancellationException("Подготовка отменена")

    private suspend fun prepareCancellable(row: FolderUploadPreparation, account: BackupAccount, budget: WorkBudget): Boolean =
        try {
            coroutineScope {
                val running = currentCoroutineContext()
                val watcher = launch {
                    dao.observeState(row.operationId).collect {
                        if (it == FolderUploadPreparation.CANCELLED) running.cancel(PreparationCancelled())
                    }
                }
                try { control.permissions { prepare(row, account, budget) } } finally { watcher.cancel() }
            }
        } catch (_: PreparationCancelled) {
            currentCoroutineContext().ensureActive()
            false
        }

    private class Retry(message: String) : Exception(message)
    private class Failure(message: String) : Exception(message)
    private class Cancelled : Exception()

    private suspend fun prepare(row: FolderUploadPreparation, account: BackupAccount, budget: WorkBudget): Boolean {
        val uri = Uri.parse(row.treeUri)
        suspend fun checkActive() {
            currentCoroutineContext().ensureActive()
            if (accounts.current() != account) throw CancellationException("Аккаунт изменился")
            if (dao.get(row.operationId)?.state != FolderUploadPreparation.PREPARING) throw Cancelled()
            if (budget.isExhausted()) throw Retry("Подготовка будет продолжена")
            if (!documents.hasBackgroundRead(uri)) throw Failure("Нет постоянного доступа к папке")
        }
        suspend fun <T> read(call: suspend () -> RemoteResult<T>): T {
            checkActive()
            return result(call())
        }
        try {
            checkActive()
            var destination = read { remote.root() }
            val path = row.destinationPath
            if (path.isEmpty() || path.first() != destination.id || path.last() != row.folderId)
                throw Failure("Путь назначения недоступен. Выберите папку заново.")
            for (id in path.drop(1)) {
                destination = read { remote.children(destination.id) }.firstOrNull { it.id == id }
                    ?: throw Failure(TransferManager.DESTINATION_GONE)
                allowed(destination, ancestor = id != row.folderId)
            }
            val jobs = ArrayList<ManualUploadJob>()
            val visited = HashSet<String>()
            suspend fun walk(id: String, name: String?, parent: FolderDto, parentPath: List<Long>, depth: Int, relative: String) {
                checkActive()
                if (!visited.add(id)) throw Failure(REPEATED_FOLDER)
                if (depth > MAX_TREE_DEPTH) throw Failure(TOO_DEEP)
                libraryNameProblem(name)?.let { throw Failure(it) }
                val folderName = name ?: throw Failure(TransferManager.NO_NAME)
                if (parent.isRoot && isReservedRootName(folderName)) throw Failure(TransferManager.RESERVED_NAME)
                val children = documents.children(uri, id) ?: throw Failure("$folderName: $UNREADABLE_FOLDER")
                checkActive()
                var target = read { remote.children(parent.id) }.firstOrNull { it.name.equals(folderName, true) }
                if (target == null) {
                    var page = 0
                    do {
                        val files = read { remote.files(parent.id, page++) }
                        if (files.items.orEmpty().any { it.originalFilename.equals(folderName, true) })
                            throw Failure(TransferManager.NAME_TAKEN_BY_FILE)
                    } while (files.hasNext)
                    checkActive()
                    // При неопределённом результате завершаем прогон: следующий сначала читает children.
                    val created = remote.createFolder(parent.id, folderName)
                    target = if (created is RemoteResult.HttpError && created.code == 409) {
                        read { remote.children(parent.id) }.firstOrNull { it.name.equals(folderName, true) }
                            ?: throw Failure(created.message)
                    } else result(created)
                }
                val folder = checkNotNull(target)
                allowed(folder)
                val folderPath = parentPath + folder.id
                if (depth == 0) dao.rootPath(row.operationId, folderPath)
                for (child in children) {
                    checkActive()
                    if (child.isDirectory) {
                        walk(child.id, child.name, folder, folderPath, depth + 1, listOf(relative, child.name.orEmpty()).filter { it.isNotEmpty() }.joinToString("/"))
                    } else {
                        if (child.isVirtual) throw Failure("${child.name}: $VIRTUAL_DOCUMENT")
                        libraryNameProblem(child.name)?.let { throw Failure("${child.name}: $it") }
                        val fileUri = documents.documentUri(uri, child.id)
                        val file = documents.describe(fileUri)
                        if (file.problem != null || file.name != child.name || file.size != child.size)
                            throw Failure("${child.name}: исходный файл недоступен или изменился")
                        jobs += ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
                            fileUri.toString(), checkNotNull(child.name), child.size, child.mimeType, child.lastModified,
                            folder.id, false, operationId = row.operationId, destinationName = folder.name,
                            destinationPath = folderPath, relativePath = listOf(relative, child.name.orEmpty()).filter { it.isNotEmpty() }.joinToString("/"))
                    }
                }
            }
            walk(DocumentsContract.getTreeDocumentId(uri), row.sourceName, destination, path, 0, "")
            checkActive()
            queue.enqueuePrepared(row, jobs)
            return false
        } catch (e: CancellationException) { throw e }
        catch (_: Cancelled) { return false }
        catch (e: Retry) {
            dao.activeState(row.operationId, FolderUploadPreparation.WAITING, e.message)
            return true
        } catch (e: Exception) {
            dao.activeState(row.operationId, FolderUploadPreparation.FAILED, e.message ?: "Ошибка подготовки папки")
            return false
        }
    }

    private fun allowed(folder: FolderDto, ancestor: Boolean = false) {
        // Отключённый источник остаётся обычной USER-папкой внутри AutoUploads.
        if ((!folder.isUser && !(ancestor && folder.isAutoUploads)) || folder.isActiveBackupSource) throw Failure("Папка управляется системой или автоматическим источником")
    }

    private fun <T> result(response: RemoteResult<T>): T = when (response) {
        is RemoteResult.Success -> response.value
        is RemoteResult.NetworkError -> throw Retry("Нет связи с сервером")
        is RemoteResult.HttpError -> if (response.code in setOf(0, 401, 408, 429) || response.code >= 500)
            throw Retry(response.message) else throw Failure(response.message)
    }
}
