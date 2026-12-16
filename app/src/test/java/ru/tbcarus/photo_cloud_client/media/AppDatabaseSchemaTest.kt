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
            assertEquals(16, db.openHelper.writableDatabase.version)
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

    private fun createExportedSchema() {
        val schema = JSONObject(File("schemas/ru.tbcarus.photo_cloud_client.core.db.AppDatabase/16.json").readText())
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
