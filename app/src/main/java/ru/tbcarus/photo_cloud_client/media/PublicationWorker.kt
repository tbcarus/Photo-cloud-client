package ru.tbcarus.photo_cloud_client.media

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.*
import ru.tbcarus.photo_cloud_client.transfer.TransferControl

@HiltWorker
class PublicationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val scheduler: PublicationScheduler,
    private val upload: ResumableUpload,
    private val clock: SyncClock
) : CoroutineWorker(context, params) {
    @javax.inject.Inject @JvmField var transferControl: TransferControl = TransferControl()

    override suspend fun doWork(): Result {
        if (!scheduler.begin(id)) return Result.success()
        try {
            return transferControl.run {
                val budget = WorkBudget(clock)
                while (!budget.isExhausted()) {
                    currentCoroutineContext().ensureActive()
                    val records = scheduler.pending()
                    if (records.isEmpty()) break
                    val now = scheduler.wallTime()
                    val due = records.filter { it.nextPollAt <= now }
                    if (due.isEmpty()) {
                        val wait = records.minOf { it.nextPollAt } - now
                        if (wait >= budget.remainingMs()) break
                        scheduler.waitForChange(wait)
                    } else {
                        for (record in due) {
                            if (budget.isExhausted()) break
                            upload.pollPublication(record.clientRequestId, budget)
                        }
                    }
                }
                Result.success()
            }
        } catch (_: TransferControl.Stopped) {
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("PublicationWorker", "Ошибка сверки публикации", e)
            return Result.retry()
        } finally {
            withContext(NonCancellable) { scheduler.finish(id) }
        }
    }
}
