package ru.tbcarus.photo_cloud_client.ui.screens.settings

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.backup.*

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FolderPresentationTest {
    private val source = BackupSource(1, "uuid", "content://com.android.externalstorage.documents/tree/primary%3ADocuments",
        "Документы", "Документы", 5, "http://fixture.invalid/", "test", RegistrationState.ACTIVE, null, SourceAccess.AVAILABLE, 1)

    @Test fun statesDoNotInventSuccessBeforeScanOrLiveUpload() {
        assertEquals("Ожидание первой проверки", folderStatus(source, null))
        assertEquals("Файлы для копирования не обнаружены", folderStatus(source.copy(lastScanAt = 1), null))
        val counts = SourceFileCounters(1, 2, 1, 0, 0, 0)
        assertEquals("Ожидают обработки и загрузки: 1 файл", folderStatus(source, counts))
        assertFalse(needsFolderAttention(source.copy(accessState = SourceAccess.UNAVAILABLE), counts))
        assertTrue(needsFolderAttention(source.copy(accessState = SourceAccess.PERMISSION_LOST), counts))
        assertEquals("Все обнаруженные файлы сохранены", folderStatus(source.copy(lastScanAt = 1), counts.copy(pending = 0)))
    }

    @Test fun fileGroupsAreDisjointAndMissingFilesAreNotCounted() {
        val files = BackupFileStatus.entries.mapIndexed { index, status -> file(index.toLong(), status) }
        val summary = folderFileSummary(files + file(99, BackupFileStatus.FAILED).copy(missingSince = 1))
        assertEquals(9, summary.total)
        assertEquals(1, summary.saved)
        assertEquals(3, summary.waiting)
        assertEquals(2, summary.processing)
        assertEquals(2, summary.errors)
        assertEquals(1, summary.skipped)
        assertEquals(3, summary.problems.size)
        assertTrue(summary.problems.none { it.status == BackupFileStatus.SYNCED })
    }

    @Test fun pathsDoNotExposeProviderIdentifiers() {
        assertEquals("Внутренняя память / Documents", localFolderPath(source))
        assertEquals("На устройстве: Документы", localFolderPath(source.copy(treeUri = "content://other/tree/opaque-123")))
        assertEquals("Внешнее хранилище / Photos", localFolderPath(source.copy(treeUri =
            "content://com.android.externalstorage.documents/tree/AB12-3456%3APhotos")))
    }

    @Test fun russianCountsAndProblemTexts() {
        assertEquals(listOf("1 файл", "2 файла", "5 файлов", "11 файлов", "21 файл", "112 файлов"),
            listOf(1, 2, 5, 11, 21, 112).map(::fileCount))
        assertEquals("Хранилище не сообщило размер файла", folderProblem(FolderBackupEngine.SIZE_UNKNOWN))
        assertFalse(folderProblem(FolderBackupEngine.ARCHIVE_MISMATCH).contains("checksum"))
    }

    private fun file(id: Long, status: BackupFileStatus) = BackupFile(id, 1, 1, "file$id", "file$id", "hidden", null,
        1, null, null, null, null, status, null, lastFailureAt = null, seenGeneration = 1, missingSince = null)
}
