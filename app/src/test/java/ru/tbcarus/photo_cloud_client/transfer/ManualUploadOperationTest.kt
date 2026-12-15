package ru.tbcarus.photo_cloud_client.transfer

import org.junit.Assert.*
import org.junit.Test
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.media.SyncConfig
import java.util.UUID

class ManualUploadOperationTest {
    private val account = BackupAccount("http://server/", "alice")
    private val operation = UUID.randomUUID().toString()
    private fun job(status: String) = ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl,
        account.accountId, "content://file", "file", 100, null, null, 7, false, operationId = operation,
        status = status)

    @Test fun mixedStatesKeepEveryComponentAndOnlyCompletedIsSaved() {
        val states = listOf(ManualUploadJob.COMPLETED, ManualUploadJob.CANCELLED, ManualUploadJob.FAILED,
            ManualUploadJob.QUEUED, ManualUploadJob.RUNNING, ManualUploadJob.VERIFYING,
            ManualUploadJob.UNCERTAIN, ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING)
        val result = manualUploadOperations(states.map(::job), account).single()
        assertEquals(ManualUploadCategory.ATTENTION, result.category)
        assertEquals(9, result.total)
        assertEquals(1, result.saved)
        assertEquals(3, result.waiting)
        assertEquals(3, result.processing)
        assertEquals(1, result.failed)
        assertEquals(1, result.cancelled)
        assertEquals(1f / 9, result.savedFraction)
        assertEquals(states.toSet(), result.jobs.map { it.status }.toSet())
    }

    @Test fun priorityAndScopeAreIndependentOfInputOrder() {
        val statuses = listOf(ManualUploadJob.CANCELLED, ManualUploadJob.QUEUED,
            ManualUploadJob.RUNNING, ManualUploadJob.FAILED)
        val jobs = statuses.mapIndexed { i, status -> job(status).copy(operationId = UUID.randomUUID().toString(), createdAt = i.toLong()) }
        val foreign = listOf(jobs[0].copy(id = "other", accountId = "bob"), jobs[1].copy(id = "server", serverUrl = "other"))
        val result = manualUploadOperations(jobs + foreign, account)
        assertEquals(ManualUploadCategory.entries, result.map { it.category })
        assertEquals(4, result.sumOf { it.total })
        assertTrue(manualUploadOperations(jobs, null).isEmpty())
        assertEquals(0f, result.last().savedFraction)
    }

    @Test fun pendingAndUncertainAreNeverFinished() {
        listOf(ManualUploadJob.UNCERTAIN, ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING).forEach {
            val result = manualUploadOperations(listOf(job(it)), account).single()
            assertNotEquals(ManualUploadCategory.FINISHED, result.category)
            assertEquals(0, result.saved)
        }
    }

    @Test fun byteProgressRequiresResumableSessionAndNeverInventsChecksumOrMultipartPercentage() {
        val small = job(ManualUploadJob.RUNNING)
        assertNull(small.byteProgress())
        assertNull(small.copy(sessionRequestId = "request").byteProgress())
        val large = small.copy(size = SyncConfig.MULTIPART_MAX_BYTES + 1)
        assertNull(large.copy(status = ManualUploadJob.VERIFYING, sessionRequestId = "request").byteProgress())
        assertNull(large.byteProgress())
        val progress = large.copy(sessionRequestId = "request", confirmedOffset = 123).byteProgress()!!
        assertEquals(123L, progress.confirmedBytes)
        assertEquals(large.size, progress.totalBytes)
    }
}
