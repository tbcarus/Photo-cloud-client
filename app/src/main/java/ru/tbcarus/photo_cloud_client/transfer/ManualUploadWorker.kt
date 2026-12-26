package ru.tbcarus.photo_cloud_client.transfer

import ru.tbcarus.photo_cloud_client.transfer.TransferControl

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import ru.tbcarus.photo_cloud_client.media.SyncClock
import ru.tbcarus.photo_cloud_client.media.WorkBudget

@HiltWorker
class ManualUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val queue: ManualUploadQueue,
    private val clock: SyncClock,
    private val folders: FolderUploadPreparer
) : CoroutineWorker(context, params) {
    @javax.inject.Inject @JvmField var transferControl: TransferControl = TransferControl()

    override suspend fun doWork(): Result = try {
        transferControl.run { doWorkActive() }
    } catch (_: TransferControl.Stopped) {
        Result.success()
    }

    private suspend fun doWorkActive(): Result = try {
        val budget = WorkBudget(clock)
        val pendingFolders = folders.run(budget)
        val files = queue.runDetailed(budget)
        when {
            pendingFolders || files == ManualQueueRun.Retry -> Result.retry()
            files is ManualQueueRun.Continue -> {
                queue.continueRun(files.delayMs)
                Result.success()
            }
            else -> Result.success()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("ManualUploadWorker", "Ошибка ручной очереди", e)
        Result.retry()
    }
}
