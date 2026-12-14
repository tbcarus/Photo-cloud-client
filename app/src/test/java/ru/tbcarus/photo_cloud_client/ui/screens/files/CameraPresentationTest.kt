package ru.tbcarus.photo_cloud_client.ui.screens.files

import org.junit.Assert.*
import org.junit.Test
import ru.tbcarus.photo_cloud_client.media.*

class CameraPresentationTest {
    private fun file(status: MediaFileStatus, id: Long = status.ordinal.toLong()) = MediaFile(
        id, uri = "content://camera/$id/$status", displayName = "$status.jpg", relativePath = "DCIM/Camera/",
        mimeType = "image/jpeg", size = 10, createdAt = 1, lastModified = 1, checksum = null, status = status)

    @Test fun everyStatusIsCountedOnceAndDeletedIsNotAnExclusion() {
        val stats = cameraStatistics(MediaFileStatus.entries.map { file(it) })
        assertEquals(CameraStatistics(7, 1, 3, 2, 1), stats)
        assertEquals(stats.detected, stats.saved + stats.waiting + stats.processing + stats.errors)
        assertEquals(CameraStatistics(0, 0, 0, 0, 0), cameraStatistics(emptyList()))
    }

    @Test fun problemsFirstThenProcessingThenWaitingWithoutSavedFiles() {
        val files = MediaFileStatus.entries.reversed().map { file(it) }
        val current = cameraCurrentFiles(files)
        assertEquals(MediaFileStatus.FAILED, current.first().status)
        assertEquals(setOf(MediaFileStatus.HASHING, MediaFileStatus.UPLOADING), current.drop(1).take(2).map { it.status }.toSet())
        assertEquals(6, current.size)
        assertTrue(current.none { it.status == MediaFileStatus.SYNCED || it.status == MediaFileStatus.LOCAL_DELETED })
    }

    private val synced = FilesUiState(cameraCheckLoaded = true,
        backupState = BackupState(BackupPhase.SYNCED, emptyList(), false, MediaFileCounters(), 1, null))
    private fun check(state: CameraCheckState, deferred: Boolean = false) = CameraCheckView(
        CameraCheck(runId = "test", state = state, stage = CameraCheckStage.SERVER,
            serverUrl = "http://fixture.invalid", accountId = "test", startedAt = 1, deferred = deferred), CameraCheckCounts())

    @Test fun checkOverridesSyncedIndexIncludingLaterAndServerFailure() {
        assertEquals("Все обнаруженные фото и видео сохранены", cameraBackupTitle(synced))
        assertEquals("Выполняется проверка резервных копий", cameraBackupTitle(synced.copy(cameraCheck = check(CameraCheckState.RUNNING))))
        for (deferred in listOf(false, true)) {
            assertEquals("Резервное копирование приостановлено до решения пользователя",
                cameraBackupTitle(synced.copy(cameraCheck = check(CameraCheckState.AWAITING_DECISION, deferred))))
        }
        assertEquals("Проверка резервных копий требует внимания", cameraBackupTitle(synced.copy(cameraCheck = check(CameraCheckState.ERROR))))
        assertFalse(cameraBackupTitle(synced.copy(cameraCheckLoaded = false)).contains("сохранены"))
    }

    @Test fun waitingDoesNotInventNetworkReasonOrSuccessfulCompletion() {
        val pending = synced.copy(backupState = synced.backupState!!.copy(phase = BackupPhase.WAITING,
            counters = MediaFileCounters(total = 1, toUpload = 1)))
        assertEquals("Ожидается обработка файлов", cameraBackupTitle(pending))
        assertEquals("Ожидается автоматический повтор", cameraBackupTitle(pending.copy(backupState = pending.backupState!!.copy(
            issues = listOf(BackupIssue(BackupIssueKind.SERVER_UNAVAILABLE))))))
    }
}
