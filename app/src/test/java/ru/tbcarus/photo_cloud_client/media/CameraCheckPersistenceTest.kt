package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase

/** Текущая БД: работа DAO и сохранение данных после повторного открытия. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CameraCheckPersistenceTest {

    private companion object {
        const val DB_NAME = "cameracheck-persistence.db"
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun cameraQueueSurvivesReopenAndCheckDaoWorks() = runBlocking {
        createCurrentDatabase { sql ->
            sql.insert("media_files", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("mediaStoreId", 1L)
                put("uploadMismatchCount", 0)
                put("collection", "IMAGE")
                put("uri", "content://media/external/images/media/1")
                put("displayName", "IMG_1.jpg")
                put("mimeType", "image/jpeg")
                put("size", 10L)
                put("createdAt", 1L)
                put("lastModified", 1L)
                put("checksum", "a".repeat(64))
                put("status", "SYNCED")
                put("retryCount", 0)
            })
        }

        val db = AppDatabase.build(context, DB_NAME)
        try {
            assertEquals(16, db.openHelper.readableDatabase.version)
            assertEquals(MediaFileStatus.SYNCED, db.mediaFileDao().getAll().first().single().status)
            assertNull(db.cameraCheckDao().get())
            assertEquals(CameraCheckCounts(), db.cameraCheckDao().counts())
            assertEquals(0, db.cameraCheckDao().countPausing())

            // Таблицы рабочие: запись проверки и набор из индекса.
            db.cameraCheckDao().put(
                CameraCheck(runId = "r", state = CameraCheckState.RUNNING, stage = CameraCheckStage.SCAN,
                    serverUrl = "https://server.example/", accountId = "a", startedAt = 1)
            )
            db.cameraCheckDao().snapshotItems()
            assertEquals(1, db.cameraCheckDao().counts().withChecksum)
            assertEquals(1, db.cameraCheckDao().countPausing())
        } finally {
            db.close()
        }
    }

    private fun createCurrentDatabase(fill: (SupportSQLiteDatabase) -> Unit) {
        val db = AppDatabase.build(context, DB_NAME)
        try {
            fill(db.openHelper.writableDatabase)
        } finally {
            db.close()
        }
    }

}
