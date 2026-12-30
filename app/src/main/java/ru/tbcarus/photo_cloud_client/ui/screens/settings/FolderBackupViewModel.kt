package ru.tbcarus.photo_cloud_client.ui.screens.settings

import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.backup.BackupSource
import ru.tbcarus.photo_cloud_client.backup.BackupSourceRepository
import ru.tbcarus.photo_cloud_client.backup.BackupTreeDao
import ru.tbcarus.photo_cloud_client.backup.BackupFile
import ru.tbcarus.photo_cloud_client.backup.RegistrationState
import ru.tbcarus.photo_cloud_client.backup.SourceFileCounters
import ru.tbcarus.photo_cloud_client.backup.SourceActionResult
import ru.tbcarus.photo_cloud_client.transfer.LocalDocuments
import ru.tbcarus.photo_cloud_client.media.reconciliationDeferred
import javax.inject.Inject

/** Папка, выбранная в SAF, до подтверждения подключения: разрешение ещё не сохранено. */
data class PickedFolder(val uri: Uri, val localName: String, val serverName: String)

data class FolderBackupUiState(
    /** null — нет входа или адреса Server: источники не показываются и не подключаются. */
    val account: BackupAccount? = null,
    val loaded: Boolean = false,
    val sources: List<BackupSource> = emptyList(),
    /** Сводка файлов по ID источника; источника без файлов в ней нет. */
    val counters: Map<Long, SourceFileCounters> = emptyMap(),
    val detailSourceId: Long? = null,
    val detailFiles: List<BackupFile>? = null,
    val picked: PickedFolder? = null,
    val busy: Boolean = false,
    val message: String? = null
)

/** Раздел Settings «Автоматическая загрузка папок»: подключение и отключение источников. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FolderBackupViewModel @Inject constructor(
    private val repository: BackupSourceRepository,
    private val accounts: BackupAccountProvider,
    private val documents: LocalDocuments,
    private val tree: BackupTreeDao
) : ViewModel() {

    @Inject lateinit var backupPause: ru.tbcarus.photo_cloud_client.media.AutomaticBackupPause
    val paused get() = backupPause.paused

    /** Отложенные SAF-публикации текущего аккаунта; UUID остаётся ключом действия. */
    @Inject lateinit var sessions: ru.tbcarus.photo_cloud_client.media.UploadSessionDao
    @Inject lateinit var resumable: ru.tbcarus.photo_cloud_client.media.ResumableUpload
    val publicationIssues by lazy {
        combine(sessions.observePublication(), accounts.observe()) { records, account ->
            records.filter { it.sourceKind == "SAF" && it.reconciliationDeferred &&
                it.serverUrl == account?.serverUrl && it.accountId == account.accountId }.map { record ->
                record to (record.sourceId.toLongOrNull()?.let { tree.file(it)?.failureReason }
                    ?: "Результат загрузки неизвестен")
            }
        }
    }

    fun retryPublication(requestId: String) = perform {
        when (resumable.retryUnresolved(requestId)) {
            is ru.tbcarus.photo_cloud_client.media.ResumableResult.Complete,
            ru.tbcarus.photo_cloud_client.media.ResumableResult.Progress -> SourceActionResult.Done
            ru.tbcarus.photo_cloud_client.media.ResumableResult.SourceChanged ->
                SourceActionResult.Failed("Исходный файл изменился или недоступен. Передача не начата.")
            else -> SourceActionResult.Failed("Назначение не подтверждено свободным. Передача не начата.")
        }
    }


    private val _uiState = MutableStateFlow(FolderBackupUiState())
    val uiState: StateFlow<FolderBackupUiState> = _uiState.asStateFlow()
    private val selectedSource = MutableStateFlow<Long?>(null)

    init {
        // Адрес восстанавливается из сохранённых настроек: Settings может открыться раньше Network.
        viewModelScope.launch { accounts.current() }
        viewModelScope.launch {
            val visibleSources = accounts.observe().flatMapLatest { account ->
                if (account == null) flowOf(null to emptyList())
                else repository.observe(account).map { account to it }
            }
            // Счётчики переиздаются при изменении backup_files, в том числе одной причины ошибки.
            combine(visibleSources, selectedSource, tree.observeCounters()) { context, id, counters ->
                Triple(context, id, counters)
            }.collectLatest { (context, id, counters) ->
                val (account, sources) = context
                val files = if (id != null && sources.any { it.id == id }) tree.files(id) else null
                val changed = account != _uiState.value.account
                _uiState.update {
                    val state = if (changed) FolderBackupUiState() else it
                    state.copy(account = account, sources = sources, loaded = true,
                        counters = counters.associateBy { c -> c.sourceId }, detailSourceId = id, detailFiles = files)
                }
                if (changed && account != null) viewModelScope.launch { repository.refreshAccess(account) }
            }
        }
    }
    /** Возврат на экран: доступ к деревьям мог быть отозван в настройках Android. */
    fun refreshAccess() {
        val account = _uiState.value.account ?: return
        viewModelScope.launch { repository.refreshAccess(account) }
    }

    /** uri = null — пользователь закрыл выбор папки: ничего не меняется. */
    fun onFolderPicked(uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { documents.treeName(uri) } ?: fallbackName(uri)
            _uiState.update { it.copy(picked = PickedFolder(uri, name, name), message = null) }
        }
    }

    fun onPickedNameChanged(name: String) {
        _uiState.update { state -> state.copy(picked = state.picked?.copy(serverName = name)) }
    }

    fun cancelPick() {
        _uiState.update { it.copy(picked = null, message = null) }
    }

    fun connect() {
        val picked = _uiState.value.picked ?: return
        perform { repository.connect(picked.uri, picked.localName, picked.serverName) }
    }

    fun retry(id: Long, serverName: String?) = perform { repository.retry(id, serverName) }

    fun selectSource(id: Long?) {
        if (selectedSource.value != id) _uiState.update { it.copy(detailSourceId = id, detailFiles = null, message = null) }
        selectedSource.value = id
    }

    fun restoreAccess(id: Long, uri: Uri?) {
        if (uri != null) perform { repository.restoreAccess(id, uri) }
    }

    /** Только подтверждённый активный источник: у ожидающих регистрации остаются повтор и отмена. */
    fun disable(source: BackupSource) {
        val folderId = source.serverRootFolderId ?: return
        if (source.registrationState != RegistrationState.ACTIVE) return
        perform { repository.disable(BackupAccount(source.serverUrl, source.accountId), folderId, source.sourceUuid) }
    }

    fun cancelFailed(id: Long) = perform {
        repository.cancelFailed(id)
        SourceActionResult.Done
    }

    private fun perform(action: suspend () -> SourceActionResult) {
        if (_uiState.value.busy) return
        _uiState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val result = action()
            _uiState.update {
                when (result) {
                    SourceActionResult.Done -> it.copy(busy = false, picked = null)
                    // Запись сохранена и видна в списке с причиной: выбор закрывается.
                    is SourceActionResult.Failed -> it.copy(busy = false, picked = null, message = result.message)
                    // Записи нет: выбранная папка и имя остаются для исправления.
                    is SourceActionResult.NotConnected -> it.copy(busy = false, message = result.message)
                }
            }
        }
    }

    // Провайдер не сообщил имя: последняя часть ID дерева, например primary:Documents → Documents.
    private fun fallbackName(uri: Uri): String =
        runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?.substringAfterLast(':')?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "Папка"
}
