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

    /** PREPARING после гибели процесса продолжает сохранённый журнал документов. */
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
            val root = read { remote.root() }
            // Проверенные в этом прогоне пути; между запусками права проверяются снова.
            val checked = mutableMapOf(listOf(root.id) to root)
            suspend fun destinationAt(path: List<Long>): FolderDto {
                checked[path]?.let { return it }
                var folder = root
                for (index in 1 until path.size) {
                    val prefix = path.take(index + 1)
                    folder = checked[prefix] ?: read { remote.children(folder.id) }
                        .firstOrNull { it.id == path[index] && it.parentId == path[index - 1] }
                        ?.also { allowed(it, ancestor = index < row.destinationPath.lastIndex); checked[prefix] = it }
                        ?: throw Failure(TransferManager.DESTINATION_GONE)
                }
                return folder
            }
            val path = row.destinationPath
            if (path.isEmpty() || path.first() != root.id || path.last() != row.folderId)
                throw Failure("Путь назначения недоступен. Выберите папку заново.")
            destinationAt(path)
            dao.start(FolderUploadEntry(row.operationId, DocumentsContract.getTreeDocumentId(uri), null,
                row.sourceName, DocumentsContract.Document.MIME_TYPE_DIR, null, null, true))
            // ID и снимки переживают смену порядка выдачи SAF и остановку между двумя файлами.
            val saved = dao.entries(row.operationId).associateByTo(mutableMapOf()) { it.documentId }
            var ordinal = saved.values.maxOf { it.ordinal }
            while (true) {
                checkActive()
                val entry = dao.nextEntry(row.operationId) ?: break
                if (entry.isDirectory && entry.depth > MAX_TREE_DEPTH) throw Failure(TOO_DEEP)
                libraryNameProblem(entry.name)?.let { throw Failure(it) }
                val name = entry.name ?: throw Failure(TransferManager.NO_NAME)
                if (!entry.isDirectory) {
                    if (entry.isVirtual) throw Failure("$name: $VIRTUAL_DOCUMENT")
                    destinationAt(entry.targetPath)
                    val fileUri = documents.documentUri(uri, entry.documentId)
                    val file = documents.describe(fileUri)
                    if (file.problem != null || file.name != name || file.size != entry.size ||
                        (entry.lastModified != null && documents.lastModified(fileUri)?.let { it != entry.lastModified } == true))
                        throw Failure("$name: исходный файл недоступен или изменился")
                    // Сохраняем уже завершённый шаг даже на границе бюджета.
                    if (!dao.checkpoint(entry.copy(prepared = true))) throw Cancelled()
                    continue
                }
                val parentPath = entry.parentDocumentId?.let { saved.getValue(it).targetPath } ?: path
                val parent = destinationAt(parentPath)
                if (parent.isRoot && isReservedRootName(name)) throw Failure(TransferManager.RESERVED_NAME)
                var folderPath = entry.targetPath
                if (folderPath.isEmpty()) {
                    suspend fun findFolder(): FolderDto? = read { remote.children(parent.id) }
                        .firstOrNull { it.parentId == parent.id && it.name.equals(name, true) }
                    suspend fun checkFiles() {
                        var page = 0 // Номер страницы файлов нужного родителя, начиная с нуля.
                        do {
                            val files = read { remote.files(parent.id, page++) }
                            if (files.items.orEmpty().any { it.originalFilename.equals(name, true) })
                                throw Failure(TransferManager.NAME_TAKEN_BY_FILE)
                        } while (files.hasNext)
                    }
                    var target = findFolder()
                    if (target == null) {
                        checkFiles()
                        checkActive()
                        val created = remote.createFolder(parent.id, name)
                        target = if (created is RemoteResult.HttpError && created.code == 409) {
                            findFolder() ?: run { checkFiles(); throw Failure(created.message) }
                        } else result(created)
                    }
                    val folder = checkNotNull(target)
                    if (folder.parentId != parent.id || !folder.name.equals(name, true))
                        throw Failure("Некорректное назначение созданной папки")
                    allowed(folder)
                    folderPath = parentPath + folder.id
                    checked[folderPath] = folder
                    // После потерянного ответа путь отсутствует: повтор сначала сверяет родителя.
                    if (!dao.checkpoint(entry.copy(targetPath = folderPath))) throw Cancelled()
                } else destinationAt(folderPath)
                if (entry.depth == 0) dao.rootPath(row.operationId, folderPath)
                checkActive()
                // Один снимок каталога; обработка каждого файла затем продолжается из Room.
                // Провайдер читается вне транзакции. Его порядок не служит курсором продолжения.
                val children = documents.children(uri, entry.documentId) ?: throw Failure("$name: $UNREADABLE_FOLDER")
                val ids = saved.keys.toMutableSet()
                val pending = children.map { child ->
                    if (!ids.add(child.id)) throw Failure(REPEATED_FOLDER)
                    FolderUploadEntry(row.operationId, child.id, entry.documentId, child.name, child.mimeType,
                        child.size, child.lastModified, child.isDirectory, child.isVirtual, entry.depth + 1,
                        listOf(entry.relativePath, child.name.orEmpty()).filter { it.isNotEmpty() }.joinToString("/"),
                        ++ordinal, if (child.isDirectory) emptyList() else folderPath)
                }
                val completed = entry.copy(targetPath = folderPath, prepared = true)
                if (!dao.checkpoint(completed, pending)) throw Cancelled()
                saved[entry.documentId] = completed
                pending.forEach { saved[it.documentId] = it }
            }
            // До этой границы записи не видны очереди; handoff фиксирует весь набор и COMPLETED вместе.
            val jobs = dao.entries(row.operationId).filter { !it.isDirectory }.map { entry ->
                ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
                    documents.documentUri(uri, entry.documentId).toString(), checkNotNull(entry.name), entry.size,
                    entry.mimeType, entry.lastModified, entry.targetPath.last(), false, operationId = row.operationId,
                    destinationName = saved.getValue(checkNotNull(entry.parentDocumentId)).name,
                    destinationPath = entry.targetPath, relativePath = entry.relativePath)
            }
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
