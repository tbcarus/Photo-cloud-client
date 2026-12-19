package ru.tbcarus.photo_cloud_client.ui.screens.activity

import org.junit.Assert.*
import org.junit.Test
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.*
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesUiState
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupUiState

class ActivitySummaryTest {
    private fun camera(counters: MediaFileCounters = MediaFileCounters(), running: Boolean = false,
                       scanned: Long? = 1L, issues: List<BackupIssue> = emptyList()) = FilesUiState(
        backupState = BackupState(if (running) BackupPhase.RUNNING else if (scanned == null || counters.toUpload > 0)
            BackupPhase.WAITING else BackupPhase.SYNCED, issues, running, counters, scanned, null), cameraCheckLoaded = true)
    private fun check(state: CameraCheckState, deferred: Boolean = false, error: CameraCheckError? = null) =
        CameraCheckView(CameraCheck(runId = "test", state = state, stage = CameraCheckStage.DONE,
            serverUrl = "http://test/", accountId = "test", startedAt = 1, deferred = deferred, error = error), CameraCheckCounts())
    private fun job(status: String) = ManualUploadJob(status, "http://test/", "test", "content://test", "file",
        1, "image/jpeg", null, 1, false, status = status, operationId = java.util.UUID.randomUUID().toString())
    private fun source(state: RegistrationState = RegistrationState.ACTIVE, access: SourceAccess = SourceAccess.AVAILABLE) =
        BackupSource(1, "test", "content://test", "Pictures", "Pictures", 1, "http://test/", "test", state, null, access, 1)
    private fun folders(vararg sources: BackupSource) = FolderBackupUiState(account = BackupAccount("http://test/", "test"),
        loaded = true, sources = sources.toList())

    @Test fun unknownAndUnscannedAreNotSuccess() {
        assertEquals("Получаем состояние…", cameraSummary(FilesUiState()).text)
        assertEquals("Получаем состояние…", cameraSummary(camera().copy(cameraCheckLoaded = false)).text)
        assertEquals("Ожидание проверки фото и видео", cameraSummary(camera(scanned = null)).text)
        assertNull(cameraSummary(camera()).warning)
        assertTrue(cameraSummary(camera()).text.contains("сохранены"))
    }
    @Test fun pendingAndRunningAreNotSuccess() {
        assertTrue(cameraSummary(camera(MediaFileCounters(toUpload = 24))).text.contains("24"))
        assertEquals("Выполняется резервное копирование", cameraSummary(camera(running = true)).text)
    }
    @Test fun networkWaitAndAutomaticRetriesAreNotActionWarnings() {
        for (kind in listOf(BackupIssueKind.UPLOAD_FAILED, BackupIssueKind.SERVER_UNAVAILABLE, BackupIssueKind.SCAN_FAILED)) {
            val summary = cameraSummary(camera(MediaFileCounters(toUpload = 2), issues = listOf(BackupIssue(kind))))
            assertNull(summary.warning)
            assertEquals("Ожидание автоматического повтора", summary.text)
        }
        assertNull(cameraSummary(camera(MediaFileCounters(toUpload = 2))).warning)
    }
    @Test fun permissionAndFailedFilesRequireAttentionEvenWhileRunning() {
        for (kind in listOf(BackupIssueKind.NO_MEDIA_PERMISSION, BackupIssueKind.FILES_FAILED)) {
            assertNotNull(cameraSummary(camera(running = true, issues = listOf(BackupIssue(kind)))).warning)
        }
    }
    @Test fun checkOverridesSyncedAndDeferredDecisionStillWarns() {
        for (deferred in listOf(false, true)) {
            val summary = cameraSummary(camera().copy(cameraCheck = check(CameraCheckState.AWAITING_DECISION, deferred)))
            assertTrue(summary.warning!!.contains("решение"))
            assertTrue(summary.text.contains("паузе"))
        }
        assertEquals("Выполняется проверка резервных копий",
            cameraSummary(camera().copy(cameraCheck = check(CameraCheckState.RUNNING))).text)
        assertNull(cameraSummary(camera().copy(cameraCheck = check(CameraCheckState.ERROR, error = CameraCheckError.SERVER_UNAVAILABLE))).warning)
        assertNotNull(cameraSummary(camera().copy(cameraCheck = check(CameraCheckState.ERROR, error = CameraCheckError.NO_MEDIA_PERMISSION))).warning)
    }
    @Test fun folderAvailabilityAndRegistration() {
        assertEquals("Получаем состояние…", foldersSummary(FolderBackupUiState()).text)
        assertEquals("Нет подключённых папок", foldersSummary(folders()).text)
        assertEquals("Подключено папок: 1", foldersSummary(folders(source())).text)
        assertNotNull(foldersSummary(folders(source(access = SourceAccess.PERMISSION_LOST))).warning)
        assertNull(foldersSummary(folders(source(access = SourceAccess.UNAVAILABLE))).warning)
        assertNull(foldersSummary(folders(source(state = RegistrationState.PENDING_REGISTRATION))).warning)
        assertNotNull(foldersSummary(folders(source(state = RegistrationState.REGISTRATION_FAILED))).warning)
        assertEquals("Резервирование папок отключено", foldersSummary(folders(source(state = RegistrationState.REMOTE_DISABLED))).text)
    }
    @Test fun completedAndCancelledManualJobsAreNotCurrent() {
        assertEquals("Нет текущих передач", transfersSummary(listOf(job(ManualUploadJob.COMPLETED), job(ManualUploadJob.CANCELLED)), TransferState.Idle).text)
    }
    @Test fun manualQueueSeparatesRunningWaitingAndFailures() {
        val statuses = listOf(ManualUploadJob.RUNNING, ManualUploadJob.VERIFYING, ManualUploadJob.QUEUED,
            ManualUploadJob.UNCERTAIN, ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING)
        val summary = transfersSummary(statuses.map(::job), TransferState.Idle)
        assertEquals("В обработке: 2 · Ожидают: 3 · Требуют внимания: 1", summary.text)
        assertNotNull(summary.warning)
        assertNotNull(transfersSummary(statuses.map(::job) + job(ManualUploadJob.FAILED), TransferState.Idle).warning)
    }
    @Test fun otherTransfersAndResultsRemainVisible() {
        assertEquals("В обработке: 1", transfersSummary(emptyList(), TransferState.Running(1, TransferKind.DOWNLOAD, 1, 1, null, 0, null)).text)
        assertNotNull(transfersSummary(emptyList(), TransferState.AwaitingDestination(1, "file")).warning)
        assertEquals("Нет текущих передач", transfersSummary(emptyList(), TransferState.Finished(1, TransferKind.DOWNLOAD)).text)
        assertNotNull(transfersSummary(emptyList(), TransferState.Finished(1, TransferKind.UPLOAD,
            issues = listOf(TransferIssue("file", "no access")))).warning)
    }
}
