package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase

/** Текущая БД: работа DAO и сохранение данных после повторного открытия. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UploadMismatchPersistenceTest {

    private companion object {
        const val DB_NAME = "uploadmismatch-persistence.db"
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun rowsSurviveAndCounterStartsAtZero() = runBlocking {
        val created = AppDatabase.build(context, DB_NAME)
        try {
            val dao = created.mediaFileDao()
            dao.insert(row(1, MediaFileStatus.SYNCED, serverFileId = 100L, retryCount = 0))
            dao.insert(row(2, MediaFileStatus.FAILED, failureReason = FailureReason.CHECKSUM_IO, retryCount = 2))
            dao.insert(row(3, MediaFileStatus.PENDING_UPLOAD, retryCount = 0))
        } finally {
            created.close()
        }

        val db = AppDatabase.build(context, DB_NAME)
        try {
            assertEquals(16, db.openHelper.readableDatabase.version)
            val rows = db.mediaFileDao().getAll().first().associateBy { it.mediaStoreId }
            assertEquals(MediaFileStatus.SYNCED, rows.getValue(1).status)
            assertEquals(100L, rows.getValue(1).serverFileId)
            assertEquals(MediaFileStatus.FAILED, rows.getValue(2).status)
            assertEquals(FailureReason.CHECKSUM_IO, rows.getValue(2).failureReason)
            assertEquals(2, rows.getValue(2).retryCount)
            assertEquals(MediaFileStatus.PENDING_UPLOAD, rows.getValue(3).status)
            assertEquals("a".repeat(64), rows.getValue(3).checksum)
            rows.values.forEach { assertEquals(0, it.uploadMismatchCount) }
        } finally {
            db.close()
        }
    }

    private fun row(
        id: Long,
        status: MediaFileStatus,
        serverFileId: Long? = null,
        failureReason: FailureReason? = null,
        retryCount: Int
    ) = MediaFile(
        mediaStoreId = id, uri = "content://media/external/images/media/$id",
        displayName = "IMG_$id.jpg", relativePath = null, mimeType = "image/jpeg",
        size = 10, createdAt = 1, lastModified = 1, checksum = "a".repeat(64),
        status = status, serverFileId = serverFileId, failureReason = failureReason, retryCount = retryCount
    )
}
