package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.library.LibraryRepository
import ru.tbcarus.photo_cloud_client.library.LibraryResult
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadQueue
import ru.tbcarus.photo_cloud_client.transfer.UploadDestination

data class PhoneUploadState(
    val uris: List<Uri> = emptyList(), val path: List<FolderDto> = emptyList(),
    val folders: List<FolderDto> = emptyList(), val busy: Boolean = false,
    val error: String? = null, val message: String? = null
)

internal fun manualFolderAllowed(folder: FolderDto) =
    (folder.isRoot || folder.isUser) && !folder.isActiveBackupSource

@HiltViewModel
class PhoneViewModel @Inject constructor(
    private val repository: LibraryRepository,
    private val accounts: BackupAccountProvider,
    private val preferences: ServerPreferences,
    private val queue: ManualUploadQueue
) : ViewModel() {
    private val mutable = MutableStateFlow(PhoneUploadState())
    val state = mutable.asStateFlow()
    val folderViewMode = preferences.phoneFolderViewMode()
    fun selectFolderView(mode: ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode) {
        viewModelScope.launch { preferences.savePhoneFolderViewMode(mode) }
    }

    fun consumeMessage() { mutable.value = mutable.value.copy(message = null) }
    private var account: ru.tbcarus.photo_cloud_client.backup.BackupAccount? = null
    // Один владелец переживает пересоздание Activity вместе с ViewModel.
    private val selectionOwner = java.util.UUID.randomUUID().toString()

    fun begin(uris: List<Uri>) {
        if (uris.isEmpty() || mutable.value.busy) return
        mutable.value = PhoneUploadState(uris = uris, busy = true)
        viewModelScope.launch {
            try {
                queue.select(selectionOwner, uris)
                account = accounts.current()
                val owner = account ?: error("Войдите в аккаунт для загрузки")
                val root = (repository.getRoot() as? LibraryResult.Success)?.value ?: error("Не удалось открыть облако")
                var path = listOf(root)
                val saved = preferences.manualDestination(owner.serverUrl, owner.accountId)
                var unavailable = saved.isNotEmpty() && saved.first() != root.id
                if (!unavailable) for (id in saved.drop(1)) {
                    val children = (repository.getChildren(path.last().id) as? LibraryResult.Success)?.value
                        ?: error("Не удалось проверить сохранённую папку")
                    val next = children.firstOrNull { it.id == id && manualFolderAllowed(it) }
                    if (next == null) { unavailable = true; break }
                    path = path + next
                }
                load(if (unavailable) listOf(root) else path,
                    if (unavailable) "Прежняя папка недоступна. Выберите другую папку назначения." else null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.value = mutable.value.copy(busy = false, error = e.message) }
        }
    }

    private suspend fun load(path: List<FolderDto>, error: String? = null) {
        val folders = (repository.getChildren(path.last().id) as? LibraryResult.Success)?.value
            ?: error("Не удалось открыть папку. Повторите выбор.")
        check(accounts.current() == account) { "Аккаунт изменился. Повторите выбор файлов." }
        mutable.value = mutable.value.copy(path = path, folders = folders.filter(::manualFolderAllowed), busy = false, error = error)
    }

    fun navigate(folder: FolderDto? = null, root: Boolean = false) {
        if (mutable.value.busy) return
        val path = if (root) mutable.value.path.take(1) else if (folder == null) mutable.value.path.dropLast(1) else mutable.value.path + folder
        if (path.isEmpty()) return
        mutable.value = mutable.value.copy(busy = true)
        viewModelScope.launch {
            try { load(path) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.value = mutable.value.copy(busy = false, error = e.message) }
        }
    }

    fun confirm() {
        val current = mutable.value
        val owner = account ?: return
        if (current.busy || current.path.isEmpty() || current.error != null) return
        mutable.value = current.copy(busy = true)
        viewModelScope.launch {
            try {
                check(accounts.current() == owner) { "Аккаунт изменился" }
                // Перепроверяем весь путь: папка могла стать частью управляемого дерева.
                var parent = (repository.getRoot() as? LibraryResult.Success)?.value ?: error("Облако недоступно")
                check(parent.id == current.path.first().id) { "Папка недоступна" }
                for (target in current.path.drop(1)) {
                    parent = (repository.getChildren(parent.id) as? LibraryResult.Success)?.value
                        ?.firstOrNull { it.id == target.id && manualFolderAllowed(it) } ?: error("Папка недоступна. Выберите другую.")
                }
                check(accounts.current() == owner) { "Аккаунт изменился" }
                preferences.saveManualDestination(owner.serverUrl, owner.accountId, current.path.map { it.id })
                queue.enqueue(UploadDestination(parent.id, parent.isRoot, parent.name, current.path.map { it.id }), current.uris, owner)
                // Room уже удерживает доступ: между экраном и очередью нет окна без потребителя.
                queue.releaseSelection(selectionOwner)
                mutable.value = PhoneUploadState(message = "Добавлено в очередь: ${phoneFileCount(current.uris.size)}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.value = mutable.value.copy(busy = false, error = e.message) }
        }
    }

    fun close() {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true)
        viewModelScope.launch {
            queue.releaseSelection(selectionOwner)
            mutable.value = PhoneUploadState()
        }
    }

    override fun onCleared() {
        // Конец владельца, а не onDispose Compose: поворот экрана не отменяет выбор.
        queue.releaseSelectionInBackground(selectionOwner)
    }
}
