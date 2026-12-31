package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
// Нативный SQLite нужен для проверки индексов через PRAGMA.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AppDatabaseSchemaTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val name = "current-schema-validation.db"

    @After fun tearDown() {
        context.deleteDatabase(name)
    }

    @Test fun exportedCurrentSchemaMatchesRoomModel() {
        createExportedSchema()
        val db = AppDatabase.build(context, name)
        try {
            assertEquals(20, db.openHelper.writableDatabase.version)
        } finally {
            db.close()
        }
    }

    @Test fun missingUniqueIndexIsRejectedByRoomValidation() {
        createExportedSchema()
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP INDEX index_backup_files_sourceId_relativePath")
        }
        val db = AppDatabase.build(context, name)
        try {
            try {
                db.openHelper.writableDatabase
                fail("Room должна отклонить схему без уникального индекса")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("backup_files"))
            }
        } finally {
            db.close()
        }
    }

    @Test fun version17MigratesWithoutLosingSession() = kotlinx.coroutines.runBlocking {
        createExportedSchema(17)
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO upload_sessions (clientRequestId,serverUrl,accountId,sourceKind,sourceId,uri,folderId,originalFilename,size,lastModified,originalMode,checksum,confirmedOffset,cancelPending,collection) VALUES ('old','server','user','MANUAL','job','uri',7,'file',100,1,0,'hash',80,0,'IMAGE')")
        }
        val db = AppDatabase.build(context, name)
        try {
            val saved = db.uploadSessionDao().get("old")!!
            assertEquals(80L, saved.confirmedOffset)
            assertEquals(0L, saved.nextPollAt)
            db.uploadSessionDao().deferPoll("old", 15_000)
            assertEquals(15_000L, db.uploadSessionDao().get("old")!!.nextPollAt)
        } finally { db.close() }
    }

    @Test fun version18PreservesDeadlineAndAdaptiveScheduleSurvivesReopen() = kotlinx.coroutines.runBlocking {
        createExportedSchema(18)
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO upload_sessions (clientRequestId,serverUrl,accountId,sourceKind,sourceId,uri,folderId,originalFilename,size,lastModified,originalMode,checksum,confirmedOffset,cancelPending,collection,nextPollAt) VALUES ('old','server','user','MANUAL','job','uri',7,'file',100,1,0,'hash',80,0,'IMAGE',25000)")
        }
        var db = AppDatabase.build(context, name)
        try {
            val saved = db.uploadSessionDao().get("old")!!
            assertEquals(25_000L, saved.nextPollAt)
            assertEquals(null, saved.finalizingStartedAt)
            assertEquals(80L, saved.confirmedOffset)
            db.uploadSessionDao().schedulePoll("old", 5_000, 0)
            db.close()
            db = AppDatabase.build(context, name)
            assertEquals(5_000L, db.uploadSessionDao().get("old")!!.nextPollAt)
            assertEquals(0L, db.uploadSessionDao().get("old")!!.finalizingStartedAt)
        } finally { db.close() }
    }

    @Test fun version19KeepsUnfinishedPreparationsJobsAndSessions() = kotlinx.coroutines.runBlocking {
        createExportedSchema(19)
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use { sql ->
            listOf("QUEUED", "PREPARING", "WAITING", "FAILED", "CANCELLED", "COMPLETED").forEach { state ->
                sql.execSQL("INSERT INTO folder_upload_preparations (operationId,serverUrl,accountId,treeUri,sourceName,folderId,isRoot,destinationPath,state,createdAt,fileCount,uploadedRootPath) VALUES (?, 'server','user','content://tree','Trip',7,0,'1,7',?,1,0,'1,7,9')", arrayOf(state, state))
            }
            sql.execSQL("INSERT INTO manual_upload_jobs (id,serverUrl,accountId,uri,name,size,folderId,isRoot,confirmedOffset,status,createdAt,operationId,destinationPath) VALUES ('job','server','user','uri','one',100,9,0,80,'RUNNING',2,'COMPLETED','1,7,9')")
            sql.execSQL("INSERT INTO upload_sessions (clientRequestId,serverUrl,accountId,sourceKind,sourceId,uri,folderId,originalFilename,size,lastModified,originalMode,checksum,confirmedOffset,cancelPending,collection,nextPollAt,finalizingStartedAt) VALUES ('session','server','user','MANUAL','job','uri',9,'one',100,1,0,'hash',80,0,'IMAGE',25000,1000)")
        }
        var db = AppDatabase.build(context, name)
        try {
            val rows = db.folderUploadDao().list("server", "user")
            assertEquals(6, rows.size)
            rows.forEach { assertEquals(it.operationId, it.state); assertEquals(listOf(1L, 7L, 9L), it.uploadedRootPath) }
            assertEquals(80L, db.manualUploadDao().get("job")!!.confirmedOffset)
            assertEquals(25_000L, db.uploadSessionDao().get("session")!!.nextPollAt)
            assertEquals(1_000L, db.uploadSessionDao().get("session")!!.finalizingStartedAt)
            assertTrue(db.folderUploadDao().entries("PREPARING").isEmpty())
            db.close()
            db = AppDatabase.build(context, name)
            assertEquals(rows, db.folderUploadDao().list("server", "user"))
            assertEquals(20, db.openHelper.writableDatabase.version)
        } finally { db.close() }
    }

    private fun createExportedSchema(version: Int = 20) {
        val schema = JSONObject(File("schemas/ru.tbcarus.photo_cloud_client.core.db.AppDatabase/$version.json").readText())
            .getJSONObject("database")
        val path = context.getDatabasePath(name).apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { sql ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices")
                for (j in 0 until (indices?.length() ?: 0)) {
                    sql.execSQL(indices!!.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            // Без room_master_table Room проверяет все таблицы, связи и индексы по модели.
            sql.version = schema.getInt("version")
        }
    }
}
