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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
        // Оба потока используют один срок; подготовка не ждёт и не занимает UploadAdmission.
        val (pendingFolders, files) = coroutineScope {
            val preparation = async { folders.run(budget) }
            val uploads = async { queue.runDetailed(budget) }
            preparation.await() to uploads.await()
        }
        when {
            files is ManualQueueRun.Continue || (pendingFolders && budget.isExhausted()) ||
                (files == ManualQueueRun.Done && queue.hasRunnableFiles()) -> {
                // Включая handoff после завершения uploads: готовая очередь не теряет пробуждение.
                queue.continueRun(if (pendingFolders && budget.isExhausted()) 0 else (files as? ManualQueueRun.Continue)?.delayMs ?: 0)
                Result.success()
            }
            pendingFolders || files == ManualQueueRun.Retry -> Result.retry()
            else -> Result.success()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("ManualUploadWorker", "Ошибка ручной очереди", e)
        Result.retry()
    }
}
