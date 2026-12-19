package ru.tbcarus.photo_cloud_client.transfer

import org.junit.Assert.*
import org.junit.Test
import ru.tbcarus.photo_cloud_client.backup.BackupAccount

class TransferOperationTest {
    private val account = BackupAccount("server", "alice")
    private fun job(id: Int, status: String = ManualUploadJob.QUEUED, op: String = "op") =
        ManualUploadJob("$id", "server", "alice", "content://file/$id", "$id.jpg", 100, null, null,
            2, false, status = status, operationId = op, destinationName = "Поездка", destinationPath = listOf(1, 2))
    private fun folder(state: String) = FolderUploadPreparation("op", "server", "alice", "content://tree",
        "Исходная папка", 1, true, "Облако", listOf(1), state = state, uploadedRootPath = listOf(1, 2))
    private fun operations(jobs: List<ManualUploadJob> = emptyList(), folders: List<FolderUploadPreparation> = emptyList(),
                           download: TransferState = TransferState.Idle) = transferOperations(jobs, folders, download, account)

    @Test fun emptyAndFiftyFilesAreZeroAndOneOperations() {
        assertTrue(operations().isEmpty())
        val result = operations((1..50).map { job(it) }).single()
        assertEquals(50, result.total)
        assertEquals("Загрузка в «Поездка»", result.title)
        assertEquals("Ожидают: 1", transferIndicator(listOf(result)))
    }
    @Test fun categoriesPrioritizeErrorsWithoutClaimingOtherFilesStopped() {
        val result = operations(listOf(job(1, ManualUploadJob.RUNNING), job(2, ManualUploadJob.FAILED),
            job(3, ManualUploadJob.COMPLETED), job(4, ManualUploadJob.CANCELLED), job(5))) .single()
        assertEquals(ManualUploadCategory.ATTENTION, result.category)
        assertEquals("Обработка / ожидание продолжения", result.status)
        assertEquals(1, result.saved)
        assertEquals(1, result.failed)
        assertEquals(1, result.cancelled)
    }
    @Test fun preparationHandoffRetainsOneIdentityAndTreeRoot() {
        val before = operations(folders = listOf(folder(FolderUploadPreparation.PREPARING))).single()
        val after = operations((1..50).map { job(it).copy(destinationPath = listOf(1, 2, 3)) },
            listOf(folder(FolderUploadPreparation.COMPLETED).copy(fileCount = 50))).single()
        assertEquals(before.id, after.id)
        assertEquals("Исходная папка", after.title)
        assertEquals(listOf(1L, 2L), after.cloudPath)
        assertEquals(ManualUploadCategory.WAITING, after.category)
        assertEquals(50, after.total)
    }
    @Test fun emptyTreeIsHistoryWithoutJobsAndCanOpenItsRoot() {
        val result = operations(folders = listOf(folder(FolderUploadPreparation.COMPLETED))).single()
        assertEquals(0, result.total)
        assertTrue(result.jobs.isEmpty())
        assertTrue(result.canOpen)
        assertEquals(ManualUploadCategory.FINISHED, result.category)
        assertEquals("", transferIndicator(listOf(result)))
    }
    @Test fun failedPreparationIsAttentionAndCancelledIsHistory() {
        assertEquals(ManualUploadCategory.ATTENTION, operations(folders = listOf(folder(FolderUploadPreparation.FAILED))).single().category)
        assertEquals(ManualUploadCategory.FINISHED, operations(folders = listOf(folder(FolderUploadPreparation.CANCELLED))).single().category)
    }
    @Test fun independentOperationsAndFinishedVariants() {
        val result = operations(listOf(job(1, ManualUploadJob.COMPLETED, "ok"), job(2, ManualUploadJob.CANCELLED, "cancel"),
            job(3, ManualUploadJob.COMPLETED, "mixed"), job(4, ManualUploadJob.CANCELLED, "mixed")))
        assertEquals(3, result.size)
        assertEquals(setOf("Сохранено в облаке", "Загрузка отменена", "Завершено частично"), result.map { it.status }.toSet())
        assertEquals("", transferIndicator(result))
    }
    @Test fun accountAndServerAreIsolated() {
        assertTrue(transferOperations(listOf(job(1)), listOf(folder(FolderUploadPreparation.FAILED)), TransferState.Idle, account.copy(accountId = "bob")).isEmpty())
        assertTrue(transferOperations(listOf(job(1)), emptyList(), TransferState.Idle, account.copy(serverUrl = "other")).isEmpty())
        assertTrue(transferOperations(listOf(job(1)), emptyList(), TransferState.AwaitingDestination(1, "x"), null).isEmpty())
    }
    @Test fun downloadAwaitingAndErrorRequireAttention() {
        assertEquals(ManualUploadCategory.ATTENTION, operations(download = TransferState.AwaitingDestination(1, "x")).single().category)
        assertEquals(ManualUploadCategory.ATTENTION, operations(download = TransferState.Finished(1, TransferKind.DOWNLOAD,
            issues = listOf(TransferIssue("x", "Ошибка")))).single().category)
        assertEquals(ManualUploadCategory.FINISHED, operations(download = TransferState.Finished(1, TransferKind.DOWNLOAD, cancelled = true)).single().category)
    }
}
