package ru.tbcarus.photo_cloud_client.media

import ru.tbcarus.photo_cloud_client.media.AutomaticBackupPause

import ru.tbcarus.photo_cloud_client.transfer.TransferControl

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import javax.inject.Inject
import ru.tbcarus.photo_cloud_client.core.server.ServerRepository
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import kotlin.coroutines.cancellation.CancellationException

/**
 * Загрузчик (A4.1): серверная обработка подготовленной Поставщиком очереди — ID Camera → pre-check → upload.
 * Прогон ограничен бюджетом времени; остаток очереди продолжает следующий прогон (A8.2).
 * Не сканирует MediaStore и не вычисляет SHA-256. При отсутствии сессии, сервера или разрешения
 * очередь остаётся в Room без изменения статусов.
 *
 * Ручная сверка Camera ([CameraCheckRepository]): её серверную стадию выполняет этот же прогон до обычных стадий.
 * Пока сверка не завершена, обычные pre-check и upload не начинаются, а начатый upload не берёт следующий файл.
 */
@HiltWorker
class UploadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val folderRepository: FolderRepository,
    private val checksumPrecheckRepository: ChecksumPrecheckRepository,
    private val fileUploadRepository: FileUploadRepository,
    private val serverRepository: ServerRepository,
    private val baseUrlProvider: BaseUrlProvider,
    private val syncStatusStore: SyncStatusStore,
    private val tokenStorage: TokenStorage,
    private val periodicSyncCoordinator: PeriodicSyncCoordinator,
    private val syncScheduler: SyncScheduler,
    private val clock: SyncClock,
    private val cameraCheck: CameraCheckRepository
) : CoroutineWorker(appContext, params) {
    @Inject lateinit var backupPause: AutomaticBackupPause
    @Inject lateinit var automaticBackupNetwork: AutomaticBackupNetwork

    companion object {
        private const val TAG = "UploadWorker"
        /** Ключ outputData с причиной остановки без синхронизации. */
        const val STOP_REASON_KEY = "stop_reason"
        const val STOP_REASON_NO_SESSION = "no_session"
        /** Ключ inputData: прогон поставлен «Повторить» ручной сверки ([SyncScheduler.retryUploadNow]). */
        const val MANUAL_RETRY_KEY = "manual_retry"
    }

    /** Server подтвердил отправленный файл в этом прогоне — для сохраняемого итога (A7.1), в том числе при ошибке. */
    private var filesUploaded = false

    @javax.inject.Inject @JvmField var transferControl: TransferControl = TransferControl()

    override suspend fun doWork(): Result = try {
        transferControl.run { doWorkActive() }
    } catch (_: TransferControl.Stopped) {
        Result.success()
    }

    private suspend fun doWorkActive(): Result {
        // Бюджет отсчитывается от начала прогона: ping, pre-check и upload расходуют его вместе.
        val budget = WorkBudget(clock)
        val result = try {
            runUpload(budget)
        } catch (e: CancellationException) {
            // Остановка worker системой: UPLOADING вернётся в PENDING_UPLOAD при следующем прогоне.
            throw e
        } catch (e: Exception) {
            // Не пробрасываем исключение наружу — даём WorkManager шанс повторить.
            Log.e(TAG, "Загрузка завершилась исключением", e)
            retryWith(SyncStatus.ERROR)
        }
        if (result !is Result.Retry || !inputData.getBoolean(MANUAL_RETRY_KEY, false)) return result
        // Ручной прогон не уходит в свой backoff: следующее «Повторить» и продолжения снова запустятся сразу.
        // Автоматический повтор — за разовой цепочкой: KEEP не трогает уже ждущую backoff, а без неё ставит одну
        // с задержкой первого backoff; дальше она повторяет с backoff. Немедленных повторов подряд нет.
        // Итог прогона уже записан.
        syncScheduler.enqueueUploadAfterFailure()
        return Result.success()
    }

    /** Временная проблема прогона: итог Загрузчика для Files и повтор WorkManager. */
    private suspend fun retryWith(problem: SyncStatus): Result {
        syncStatusStore.recordUploaderRun(problem, filesUploaded)
        return if (::backupPause.isInitialized && backupPause.isPaused() && !cameraCheck.awaitsServer()) Result.success() else Result.retry()
    }

    private suspend fun runUpload(budget: WorkBudget): Result {
        // Без пары авторизованные стадии гарантированно получат 401: до сетевых запросов останавливаем фон и не просим retry.
        if (tokenStorage.getTokens() == null) {
            Log.w(TAG, "Нет сессии — фоновая загрузка остановлена до входа")
            cameraCheck.markServerError(CameraCheckError.NOT_SIGNED_IN)
            // Отсутствие входа UI проверяет по актуальной паре — итог прогона не пишется.
            // Последнее действие прогона: reconcile без пары отменяет periodic Загрузчика; Поставщик продолжает работу.
            // Если это сам periodic, WorkManager остановит уже завершающийся прогон — повтора не будет.
            periodicSyncCoordinator.reconcile()
            return Result.success(workDataOf(STOP_REASON_KEY to STOP_REASON_NO_SESSION))
        }

        if (::backupPause.isInitialized && backupPause.isPaused() && !cameraCheck.awaitsServer() &&
            !fileUploadRepository.awaitingPublication()) return Result.success()

        // Пауза ручной сверки без её серверной стадии: Server не нужен, очередь ждёт решения пользователя.
        val serverCheck = cameraCheck.awaitsServer()
        if (!serverCheck && cameraCheck.isUploadPaused()) {
            Log.i(TAG, "Camera upload приостановлен ручной сверкой")
            return Result.success()
        }

        // Адрес берём из сохранённых настроек, а не из памяти: процесс мог быть запущен WorkManager без UI,
        // а пользователь — сменить адрес после прошлого прогона.
        val baseUrl = baseUrlProvider.reload()
        if (baseUrl.isBlank()) {
            Log.w(TAG, "Адрес сервера не задан — откладываем загрузку")
            cameraCheck.markServerError(CameraCheckError.NO_SERVER_ADDRESS)
            // Отсутствие адреса UI проверяет по сохранённым настройкам: это не недоступность Server, итог не пишется.
            return Result.retry()
        }
        val allowedNetwork = if (::automaticBackupNetwork.isInitialized) automaticBackupNetwork.current() else null
        if (::automaticBackupNetwork.isInitialized && allowedNetwork == null) {
            return Result.success(workDataOf(STOP_REASON_KEY to "network_paused"))
        }
        // Быстрая проверка доступности сервера через существующую тестовую ручку (GET /api/v1/test).
        // Если сервер недоступен — не гоняем pre-check и upload впустую в timeout, а сразу просим повтор.
        if (serverRepository.testConnection(baseUrl, allowedNetwork).isFailure) {
            Log.w(TAG, "Сервер недоступен — откладываем загрузку")
            cameraCheck.markServerError(CameraCheckError.SERVER_UNAVAILABLE)
            return retryWith(SyncStatus.SERVER_UNAVAILABLE)
        }

        // Upload читает исходные файлы: без общего доступа каждая строка ушла бы в постоянный FAILED(PERMISSION).
        // Фоновый worker не может запросить разрешение — очередь не трогаем, без retry.
        if (!applicationContext.hasAnyMediaReadPermission()) {
            Log.w(TAG, "Нет полного доступа к фото — загрузка пропущена, очередь сохранена")
            cameraCheck.markServerError(CameraCheckError.NO_MEDIA_PERMISSION)
            return Result.success()
        }

        // ID Camera нужен до первого файла: без него очередь ждёт повтора, файлы не отправляются и не становятся FAILED.
        val cameraFolderId = when (val folder = folderRepository.resolveCameraFolderId(allowedNetwork)) {
            is CameraFolderOutcome.Success -> folder.folderId
            is CameraFolderOutcome.Error -> {
                Log.w(TAG, "Не удалось получить папку Camera — откладываем загрузку: ${folder.message}")
                cameraCheck.markServerError(CameraCheckError.SERVER_ERROR)
                return retryWith(SyncStatus.ERROR)
            }
        }

        // Серверная стадия ручной сверки — с той же CAMERA и тем же бюджетом.
        if (serverCheck) {
            // Стадию может начать прогон ручной цепочки, пока разовый ещё досылает файл: ответ Server о нём
            // должен учитывать эту отправку, как когда стадия шла в той же цепочке после него.
            fileUploadRepository.awaitIdle()
            when (val outcome = cameraCheck.checkOnServer(cameraFolderId, budget)) {
                is ServerCheckOutcome.Failed -> {
                    // Смена назначения и отсутствие входа повтором не устраняются: ждут пользователя.
                    if (!outcome.retry) return Result.success()
                    val problem = if (outcome.error == CameraCheckError.SERVER_UNAVAILABLE) {
                        SyncStatus.SERVER_UNAVAILABLE
                    } else {
                        SyncStatus.ERROR
                    }
                    return retryWith(problem)
                }
                is ServerCheckOutcome.Remaining -> {
                    // Бюджет исчерпан: продолжение — только при прогрессе, как у обычных стадий. В цепочке ручных
                    // прогонов, а не разовой: та может ждать backoff, а сверка при доступном Server ждать не должна.
                    if (outcome.progressed) syncScheduler.continueUploadNow().await()
                    syncStatusStore.recordUploaderRun(problem = null, filesUploaded = false)
                    return Result.success()
                }
                ServerCheckOutcome.Done, ServerCheckOutcome.NotActive -> Unit
            }
        }
        // Сверка ждёт решения (или запущена во время прогона): обычные стадии не выполняются.
        if (cameraCheck.isUploadPaused() || (::backupPause.isInitialized && backupPause.isPaused() &&
                !fileUploadRepository.awaitingPublication())) return Result.success()

        // Pre-check: CHECKSUM_READY → SYNCED (existing) или PENDING_UPLOAD (missing).
        val precheck = when (val outcome = checksumPrecheckRepository.runCameraPrecheck(cameraFolderId, budget, { cameraCheck.isUploadPaused() || (::backupPause.isInitialized && backupPause.isPaused()) })) {
            is ChecksumPrecheckOutcome.Success -> outcome.result
            is ChecksumPrecheckOutcome.Error -> return retryWith(SyncStatus.ERROR)
        }

        // Upload: UPLOADING → PENDING_UPLOAD восстанавливается в начале стадии.
        // FAILED-записи считаем терминальными для текущего этапа.
        // Бюджет исчерпан на pre-check — upload в этом прогоне не начинается: стадии не чередуются.
        val upload: UploadResult?
        val retryNeeded: Boolean
        if (budget.isExhausted()) {
            upload = null
            retryNeeded = false
        } else when (val outcome = fileUploadRepository.uploadPendingCameraFiles(cameraFolderId, budget, cameraCheck::isUploadPaused)) {
            is UploadOutcome.Success -> {
                upload = outcome.result
                // Осталась очередь из-за transient-ошибки → просим повтор.
                retryNeeded = outcome.result.leftPending > 0
            }
            is UploadOutcome.Error -> {
                upload = outcome.result
                // Прогон upload оборвался на transient-ошибке → повтор.
                retryNeeded = true
            }
        }

        // Несовпадение checksum вернуло строки в PENDING (Q-02): повторный hash — работа Поставщика. Его продолжение
        // ставится после текущего прогона, а не KEEP: уже завершающий хеширование прогон эти строки не возьмёт.
        // Регистрация подтверждается до продолжения; её сбой — ошибка прогона (retry), строки остаются в PENDING.
        if ((upload?.rehashQueued ?: 0) > 0) {
            syncScheduler.continueProvider().await()
            Log.i(TAG, "Несовпадение checksum upload — зарегистрировано продолжение Поставщика")
        }

        // Время отправки фиксируется один раз за прогон: existing pre-check — не передача файла.
        filesUploaded = (upload?.succeeded ?: 0) > 0

        if (::backupPause.isInitialized && backupPause.isPaused() && upload?.waitingMs == null) {
            syncStatusStore.recordUploaderRun(problem = if (retryNeeded) SyncStatus.RETRY_SCHEDULED else null, filesUploaded = filesUploaded)
            return Result.success()
        }

        if (retryNeeded) {
            // Осталась очередь / transient error на upload — WorkManager повторит.
            // Политика ошибок важнее продолжения: штатное продолжение здесь не регистрируется.
            return retryWith(SyncStatus.RETRY_SCHEDULED)
        }

        upload?.waitingMs?.let {
            syncScheduler.deferUpload(it)
            syncStatusStore.recordUploaderRun(problem = null, filesUploaded = filesUploaded)
            return Result.success(buildOutput(precheck, upload))
        }

        // Очередь осталась (бюджет исчерпан или Поставщик добавил строки) — следующий прогон продолжит её
        // по состоянию Room, в том числе если бюджет закончился до первой отправки.
        // Регистрация подтверждается записью в базу WorkManager до возврата success; её сбой — ошибка прогона (retry).
        val progress = precheck.existing + precheck.pendingUpload + (upload?.attempted ?: 0)
        if ((progress > 0 || budget.isExhausted()) && fileUploadRepository.hasQueuedWork()) {
            syncScheduler.deferUpload(0)
            Log.i(TAG, "Очередь Загрузчика не исчерпана — зарегистрировано продолжение")
        }
        // Успех прогона снимает проблему Загрузчика, но не означает пустой очереди: её показывают счётчики Room.
        syncStatusStore.recordUploaderRun(problem = null, filesUploaded = filesUploaded)
        return Result.success(buildOutput(precheck, upload))
    }

    /** Минимальная сводка по стадиям — для логов/диагностики через outputData. */
    private fun buildOutput(precheck: ChecksumPrecheckResult, upload: UploadResult?): Data = workDataOf(
        "precheck_checked" to precheck.checked,
        "upload_attempted" to (upload?.attempted ?: 0),
        "upload_succeeded" to (upload?.succeeded ?: 0),
        "upload_failed" to (upload?.failed ?: 0),
        "upload_left_pending" to (upload?.leftPending ?: 0)
    )
}
