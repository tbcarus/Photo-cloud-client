package ru.tbcarus.photo_cloud_client.ui.screens.network

import kotlinx.coroutines.CancellationException
import ru.tbcarus.photo_cloud_client.backup.FolderBackupScheduler
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadScheduler
import ru.tbcarus.photo_cloud_client.auth.AuthRepository
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.server.ServerRepository
import ru.tbcarus.photo_cloud_client.core.server.buildBaseUrl
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.PeriodicSyncCoordinator
import ru.tbcarus.photo_cloud_client.ui.components.ConnectionStatus
import javax.inject.Inject

@HiltViewModel
class NetworkViewModel @Inject constructor(
    private val baseUrlProvider: BaseUrlProvider,
    private val serverPreferences: ServerPreferences,
    private val serverRepository: ServerRepository,
    private val periodicSyncCoordinator: PeriodicSyncCoordinator,
    private val authRepository: AuthRepository
) : ViewModel() {

    @Inject lateinit var manualScheduler: ManualUploadScheduler
    @Inject lateinit var folderScheduler: FolderBackupScheduler

    private val _uiState = MutableStateFlow(NetworkUiState())
    val uiState: StateFlow<NetworkUiState> = _uiState

    init {
        viewModelScope.launch {
            val (ip, port) = serverPreferences.connection().first()
            // Адрес в памяти восстанавливается тем же правилом, что и в UploadWorker.
            baseUrlProvider.reload()
            _uiState.update { it.copy(initialized = true, configured = baseUrlProvider.isReady) }
            if (!ip.isNullOrEmpty() && !port.isNullOrEmpty()) {
                _uiState.update { it.copy(ip = ip, port = port) }
                testConnection()
            }
            // baseUrl восстановлен (или нет) — переоцениваем фоновые задачи от текущего состояния.
            periodicSyncCoordinator.reconcile()
        }
    }

    fun onIpChange(newIp: String) = _uiState.update { it.copy(ip = newIp) }
    fun onPortChange(newPort: String) = _uiState.update { it.copy(port = newPort) }
    fun clearMessage() = _uiState.update { it.copy(message = null) }

    fun testConnection() {
        if (uiState.value.isLoading) return
        val ip = uiState.value.ip.trim()
        val port = uiState.value.port.trim()

        val baseUrl = buildBaseUrl(ip, port)
        if (baseUrl == null) {
            _uiState.update {
                it.copy(connectionStatus = ConnectionStatus.ERROR, message = "Введите корректные IP и порт")
            }
            return
        }
        Log.d("BASE_URL", baseUrl)

        _uiState.update { it.copy(isLoading = true, message = null) }

        viewModelScope.launch {
            val addressChanged = baseUrlProvider.baseUrl != baseUrl
            val oldUrl = baseUrlProvider.baseUrl
            val pause = if (addressChanged) authRepository.transferControl.pause() else null
            val result = try {
                pause?.await()
                val message = serverRepository.testConnection(baseUrl).getOrThrow()
                if (addressChanged) {
                    val account = authRepository.verifyAddress(baseUrl)
                    if (account != null && oldUrl.isNotBlank()) serverPreferences.rebindConnection(ip, port, oldUrl, account)
                    else serverPreferences.saveConnection(ip, port)
                }
                baseUrlProvider.baseUrl = baseUrl
                Result.success(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                if (pause != null) {
                    authRepository.transferControl.resume(pause)
                    if (::manualScheduler.isInitialized) manualScheduler.resume()
                    if (::folderScheduler.isInitialized) folderScheduler.continueRun()
                    periodicSyncCoordinator.signalUpload()
                }
            }
            result.fold(
                onSuccess = { message ->
                    if (addressChanged) periodicSyncCoordinator.reconcile()
                    _uiState.update {
                        it.copy(configured = true, isLoading = false, connectionStatus = ConnectionStatus.SUCCESS, message = message)
                    }
                },
                onFailure = { error ->
                    Log.e("NetworkViewModel", "Ошибка подключения", error)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            connectionStatus = ConnectionStatus.ERROR,
                            message = error.localizedMessage ?: "Неизвестная ошибка"
                        )
                    }
                }
            )
        }
    }
}
