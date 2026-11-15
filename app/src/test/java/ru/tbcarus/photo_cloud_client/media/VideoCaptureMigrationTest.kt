package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VideoCaptureMigrationTest {
    @Test fun version13SessionAndCameraQueueSurviveWithUnknownDate() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "video-date-${UUID.randomUUID()}.db"
        val schema = JSONObject(File("schemas/ru.tbcarus.photo_cloud_client.core.db.AppDatabase/13.json").readText())
            .getJSONObject("database")
        val file = context.getDatabasePath(name).apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices")
                if (indices != null) for (j in 0 until indices.length()) {
                    old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO media_files (mediaStoreId, uri, displayName, mimeType, size, createdAt, lastModified, status, retryCount, uploadMismatchCount, collection) VALUES (1, 'content://video/1', 'v.mp4', 'video/mp4', 11, 123, 123, 'PENDING_UPLOAD', 0, 0, 'VIDEO')")
            old.execSQL("INSERT INTO upload_sessions (clientRequestId, serverUrl, accountId, sourceKind, sourceId, uri, folderId, originalFilename, size, lastModified, originalMode, checksum, confirmedOffset, cancelPending, collection) VALUES ('request-1', 'http://server/', 'user', 'CAMERA', 'content://video/1', 'content://video/1', 7, 'v.mp4', 52428801, 123, 0, '${"a".repeat(64)}', 100, 0, 'VIDEO')")
            old.version = 13
        }
        try {
            val db = AppDatabase.build(context, name)
            assertEquals(14, db.openHelper.readableDatabase.version)
            val media = db.mediaFileDao().getByUri("content://video/1")!!
            assertEquals(MediaFileStatus.PENDING_UPLOAD, media.status)
            assertNull(media.dateTaken)
            val session = db.uploadSessionDao().get("request-1")!!
            assertEquals(100L, session.confirmedOffset)
            assertNull(session.capturedAt)
            db.close()
        } finally {
            context.deleteDatabase(name)
        }
    }
}
