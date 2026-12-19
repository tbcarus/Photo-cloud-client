package ru.tbcarus.photo_cloud_client.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.tbcarus.photo_cloud_client.core.server.BackupNetworkMode
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.media.PeriodicSyncCoordinator
import ru.tbcarus.photo_cloud_client.media.SyncScheduler
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val periodicSyncCoordinator: PeriodicSyncCoordinator,
    private val syncScheduler: SyncScheduler,
    private val pause: ru.tbcarus.photo_cloud_client.media.AutomaticBackupPause,
    private val folders: ru.tbcarus.photo_cloud_client.backup.FolderBackupScheduler,
    private val serverPreferences: ServerPreferences
) : ViewModel() {

    val paused = pause.paused.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val connection = serverPreferences.connection().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null to null)
    val libraryView = serverPreferences.libraryViewMode().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode.DEFAULT)
    val cameraView = serverPreferences.libraryViewMode(true).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode.CAMERA_DEFAULT)
    val phoneView = serverPreferences.phoneFolderViewMode().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode.DEFAULT)
    val saving = kotlinx.coroutines.flow.MutableStateFlow(false)
    val error = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    fun setPaused(value: Boolean) {
        if (saving.value) return
        saving.value = true
        error.value = null
        viewModelScope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    pause.setPaused(value)
                    if (!value) {
                        periodicSyncCoordinator.reconcile()
                        // Продолжение переживает завершение уже работающего задания, в отличие от KEEP.
                        syncScheduler.signalProvider()
                        syncScheduler.signalUpload()
                        folders.signalResume()
                    }
                }
            } catch (e: Exception) { error.value = "Не удалось изменить паузу: ${e.localizedMessage}" }
            finally { saving.value = false }
        }
    }

    fun selectView(mode: ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode, target: Int) {
        viewModelScope.launch {
            if (target == 2) serverPreferences.savePhoneFolderViewMode(mode)
            else serverPreferences.saveLibraryViewMode(mode, target == 1)
        }
    }

    val backupNetworkMode = serverPreferences.backupNetworkMode()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupNetworkMode.WIFI_ONLY)

    fun setBackupNetworkMode(mode: BackupNetworkMode) {
        viewModelScope.launch { serverPreferences.saveBackupNetworkMode(mode) }
    }

    /**
     * Вызывать, когда в Settings появился полный доступ к фото (ответ на запрос или возврат из настроек Android).
     * Включает автосинк (наблюдатель MediaStore, observer, periodic) и сразу ставит разовый Поставщик,
     * чтобы scan и hash не ждали periodic.
     */
    fun onMediaPermissionGranted() {
        periodicSyncCoordinator.reconcile()
        syncScheduler.enqueueProvider()
    }

    fun onMediaPermissionChanged(hasAnyFullAccess: Boolean) {
        periodicSyncCoordinator.reconcile()
        if (hasAnyFullAccess) syncScheduler.enqueueProvider()
    }
}
