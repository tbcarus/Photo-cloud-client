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
