package ru.tbcarus.photo_cloud_client.transfer

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.media.UploadSessionRecord
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ManualSessionRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val checksum = "a".repeat(64)
    private fun job() = ManualUploadJob("job", "http://server/", "user", "content://file", "file", 100,
        null, 1, 7, false, checksum, "old", status = ManualUploadJob.RUNNING, operationId = "group")
    private fun session() = UploadSessionRecord("old", "http://server/", "user", "MANUAL", "job",
        "content://file", 7, "file", 100, 1, false, checksum, "remote", 80)

    @Test fun publicationRollbackAndReopenPreserveReconciliationThenCommitTogether() = runBlocking {
        val name = "publication-${UUID.randomUUID().toString().take(8)}.db"
        var db = AppDatabase.build(context, name)
        try {
            db.manualUploadDao().insert(listOf(job().copy(status = ManualUploadJob.CANCEL_PENDING)))
            db.uploadSessionDao().insert(session())
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER stop_delete BEFORE DELETE ON upload_sessions BEGIN SELECT RAISE(ABORT, 'crash'); END")
            try { db.manualUploadDao().finishSession("job", "old", true); fail("Expected rollback") }
            catch (_: android.database.sqlite.SQLiteException) { }
            db.close()
            db = AppDatabase.build(context, name)
            assertEquals(ManualUploadJob.CANCEL_PENDING, db.manualUploadDao().get("job")!!.status)
            assertEquals(0L, db.manualUploadDao().get("job")!!.confirmedOffset)
            assertNotNull(db.uploadSessionDao().get("old"))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER stop_delete")
            assertTrue(db.manualUploadDao().finishSession("job", "old", true))
            db.close()
            db = AppDatabase.build(context, name)
            assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("job")!!.status)
            assertEquals(100L, db.manualUploadDao().get("job")!!.confirmedOffset)
            assertNull(db.uploadSessionDao().get("old"))
            assertFalse(db.manualUploadDao().finishSession("job", "old", false))
            assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("job")!!.status)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun expiredRotationSurvivesReopenAndCannotRestartCancelledJob() = runBlocking {
        val name = "expired-${UUID.randomUUID().toString().take(8)}.db"
        var db = AppDatabase.build(context, name)
        try {
            db.manualUploadDao().insert(listOf(job()))
            db.uploadSessionDao().insert(session())
            assertTrue(db.manualUploadDao().restartExpired("job", "old", "new"))
            db.close()
            db = AppDatabase.build(context, name)
            assertEquals("new", db.manualUploadDao().get("job")!!.sessionRequestId)
            assertNull(db.uploadSessionDao().get("old"))
            assertFalse(db.manualUploadDao().restartExpired("job", "old", "another"))
            db.manualUploadDao().requestCancel("job")
            assertFalse(db.manualUploadDao().restartExpired("job", "new", "another"))
            assertEquals("new", db.manualUploadDao().get("job")!!.sessionRequestId)
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
