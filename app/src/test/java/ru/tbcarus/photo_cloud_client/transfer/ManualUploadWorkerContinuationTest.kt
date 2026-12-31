package ru.tbcarus.photo_cloud_client.transfer

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.media.SyncClock
import ru.tbcarus.photo_cloud_client.media.WorkBudget

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ManualUploadWorkerContinuationTest {
    @Test fun preparationBudgetContinuesButUnavailableWorkDoesNotSpin() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        suspend fun run(pending: Boolean, exhaust: Boolean, files: ManualQueueRun): Pair<ListenableWorker.Result, Int> {
            var now = 0L // Миллисекунды общего бюджета обоих потоков Worker.
            var continuations = 0
            val folders = mock(FolderUploadPreparer::class.java) { call ->
                if (call.method.name == "run") {
                    if (exhaust) now = ru.tbcarus.photo_cloud_client.media.SyncConfig.WORKER_TIME_BUDGET_MS
                    pending
                } else org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
            }
            val queue = mock(ManualUploadQueue::class.java) { call ->
                when (call.method.name) {
                    "runDetailed" -> files
                    "hasRunnableFiles" -> false
                    "continueRun" -> {
                        if (pending && !exhaust && files is ManualQueueRun.Continue)
                            assertEquals(files.delayMs, call.getArgument<Long>(0))
                        continuations++; Unit
                    }
                    else -> org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
                }
            }
            val factory = object : WorkerFactory() {
                override fun createWorker(c: Context, name: String, params: WorkerParameters) =
                    ManualUploadWorker(c, params, queue, SyncClock { now }, folders)
            }
            val worker = androidx.work.testing.TestListenableWorkerBuilder<ManualUploadWorker>(context)
                .setWorkerFactory(factory).build()
            return worker.doWork() to continuations
        }
        assertEquals(ListenableWorker.Result.success() to 1, run(true, true, ManualQueueRun.Done))
        assertEquals(ListenableWorker.Result.retry() to 0, run(true, false, ManualQueueRun.Done))
        assertEquals(ListenableWorker.Result.success() to 1, run(true, false, ManualQueueRun.Continue(15_000)))
        assertEquals(ListenableWorker.Result.success() to 0, run(false, false, ManualQueueRun.AwaitingPublication))
        assertEquals(ListenableWorker.Result.success() to 0, run(false, false, ManualQueueRun.Done))
    }

    @Test fun continuationThenWaitThenDoneSchedulesWithoutBackoff() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val folders = mock(FolderUploadPreparer::class.java) { invocation ->
            if (invocation.method.name == "run") false else org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation)
        }
        val scheduler = ManualUploadScheduler(context, mock(BackupAccountProvider::class.java))
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val queue = mock(ManualUploadQueue::class.java) { invocation ->
            when (invocation.method.name) {
                "runDetailed" -> listOf(ManualQueueRun.Continue(), ManualQueueRun.Continue(15_000), ManualQueueRun.Done)[runs.getAndIncrement()]
                "hasRunnableFiles" -> false
                "continueRun" -> { runBlocking { scheduler.continueRun(invocation.getArgument(0)) }; Unit }
                else -> org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
                if (workerClassName == ManualUploadWorker::class.java.name)
                    ManualUploadWorker(appContext, workerParameters, queue, SyncClock.SYSTEM, folders) else null
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build())
        val manager = WorkManager.getInstance(context)
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        fun work() = manager.getWorkInfosForUniqueWork("manual_library_upload").get()
        fun until(condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!condition() && System.currentTimeMillis() < deadline) {
                work().filter { it.state == WorkInfo.State.ENQUEUED }.forEach { driver.setAllConstraintsMet(it.id) }
                Thread.sleep(10)
            }
            assertTrue(condition())
        }
        scheduler.enqueue()
        until { work().size == 3 && work().count { it.state == WorkInfo.State.SUCCEEDED } == 2 }
        val delayed = work().single { !it.state.isFinished }
        assertEquals(15_000L, delayed.initialDelayMillis)
        assertEquals(0, delayed.runAttemptCount)
        scheduler.continueRun(15_000)
        assertEquals(3, work().size)
        driver.setInitialDelayMet(delayed.id)
        until { work().all { it.state.isFinished } }
        assertEquals(3, work().size)
        assertTrue(work().all { it.state == WorkInfo.State.SUCCEEDED && it.runAttemptCount == 1 })
    }
}
