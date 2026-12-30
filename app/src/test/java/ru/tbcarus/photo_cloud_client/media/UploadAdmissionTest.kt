package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UploadAdmissionTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val name = "admission-${UUID.randomUUID()}.db"
    private lateinit var db: AppDatabase
    private lateinit var admission: UploadAdmission

    @Before fun setup() {
        db = AppDatabase.build(context, name)
        admission = UploadAdmission(db.uploadSessionDao())
    }

    @After fun close() { db.close(); context.deleteDatabase(name) }

    private fun record(id: String, due: Long = 1) = UploadSessionRecord(id, "http://test/", "user",
        "CAMERA", id, "content://test/$id", 7, "$id.mp4", 100, 1, false, "a".repeat(64),
        serverSessionId = id, confirmedOffset = 100, nextPollAt = due)

    @Test fun twoRoundsUseQueueOrderRatherThanArrivalOrder() = runBlocking {
        val starts = mutableListOf<String>()
        val first = admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!
        starts += "CAMERA1"
        val library = async(start = CoroutineStart.UNDISPATCHED) {
            admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED)!!
        }
        val saf = async(start = CoroutineStart.UNDISPATCHED) {
            admission.acquire(UploadQueue.SAF, WorkBudget.UNLIMITED)!!
        }
        yield()
        assertFalse(library.isCompleted)
        assertFalse(saf.isCompleted)
        first.release()
        val s1 = saf.await(); starts += "SAF-folder1"
        val camera2 = async(start = CoroutineStart.UNDISPATCHED) {
            admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!
        }
        s1.release()
        val l1 = library.await(); starts += "LIBRARY1"
        val saf2 = async(start = CoroutineStart.UNDISPATCHED) {
            admission.acquire(UploadQueue.SAF, WorkBudget.UNLIMITED)!!
        }
        l1.release()
        val c2 = camera2.await(); starts += "CAMERA2"
        val library2 = async(start = CoroutineStart.UNDISPATCHED) {
            admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED)!!
        }
        c2.release()
        val s2 = saf2.await(); starts += "SAF-folder2"
        s2.release()
        library2.await().release(); starts += "LIBRARY2"
        assertEquals(listOf("CAMERA1", "SAF-folder1", "LIBRARY1", "CAMERA2", "SAF-folder2", "LIBRARY2"), starts)
    }

    @Test fun handoffBeforeReleaseBlocksBothWaitersAndReopenKeepsOldWaits() = runBlocking {
        db.uploadSessionDao().insert(record("old"))
        val current = admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!
        val saf = async(start = CoroutineStart.UNDISPATCHED) { admission.acquire(UploadQueue.SAF, WorkBudget.UNLIMITED) }
        val small = async(start = CoroutineStart.UNDISPATCHED) { admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED) }
        db.uploadSessionDao().insert(record("lost-complete"))
        current.release()
        assertNull(saf.await()); assertNull(small.await())
        db.uploadSessionDao().insert(record("legacy-third"))
        db.close()
        db = AppDatabase.build(context, name)
        admission = UploadAdmission(db.uploadSessionDao())
        assertEquals(3, db.uploadSessionDao().countActivePublications())
        assertNull(admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED))
        db.uploadSessionDao().delete("lost-complete")
        assertNull(admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED))
        db.uploadSessionDao().deferPoll("legacy-third", PublicationState.DEFERRED)
        admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED)!!.release()
        assertNotNull(db.uploadSessionDao().get("old"))
    }

    @Test fun cancelledWaiterAndOwnerCannotLeavePermanentLease() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val owner = launch {
            val lease = admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!
            try { started.complete(Unit); awaitCancellation() } finally { lease.release() }
        }
        started.await()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { admission.acquire(UploadQueue.SAF, WorkBudget.UNLIMITED) }
        cancelled.cancelAndJoin()
        val library = async(start = CoroutineStart.UNDISPATCHED) { admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED) }
        owner.cancelAndJoin()
        withTimeout(3_000) { library.await()!!.release() }
        admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!.release()
    }

    @Test fun pauseNetworkChangeAndBudgetAreRecheckedBeforeGrant() = runBlocking {
        val first = admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!
        var network = true
        var paused = false
        var now = 0L
        val budget = WorkBudget(SyncClock { now }, 100)
        val saf = async(start = CoroutineStart.UNDISPATCHED) {
            admission.acquire(UploadQueue.SAF, WorkBudget.UNLIMITED) { network && !paused }
        }
        val library = async(start = CoroutineStart.UNDISPATCHED) { admission.acquire(UploadQueue.LIBRARY, budget) }
        network = false; paused = true; now = 100
        first.release()
        assertNull(saf.await()); assertNull(library.await())
        repeat(3) { admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!.release() }
    }

    @Test fun mixedHttpTransfersUseOneChannelForTwoRounds() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val starts = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                starts += request.path!!
                try {
                    if (request.path == "/camera1") {
                        entered.countDown()
                        check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return okhttp3.mockwebserver.MockResponse().setResponseCode(204)
                } finally { active.decrementAndGet() }
            }
        }
        server.start()
        val client = okhttp3.OkHttpClient()
        suspend fun send(queue: UploadQueue, path: String, size: Int) {
            val lease = admission.acquire(queue, WorkBudget.UNLIMITED)!!
            try {
                withContext(Dispatchers.IO) {
                    val body = okhttp3.RequestBody.create(null, ByteArray(size))
                    val request = okhttp3.Request.Builder().url(server.url(path))
                        .method(if (size > 1024) "PATCH" else "POST", body).build()
                    client.newCall(request).execute().use { assertEquals(204, it.code) }
                }
            } finally { lease.release() }
        }
        try {
            val camera = async { send(UploadQueue.CAMERA, "/camera1", 4096); send(UploadQueue.CAMERA, "/camera2", 64) }
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, java.util.concurrent.TimeUnit.SECONDS) })
            // Library приходит во время PATCH, раньше SAF; порядок всё равно задаёт круг.
            val library = async(start = CoroutineStart.UNDISPATCHED) {
                send(UploadQueue.LIBRARY, "/library1", 64); send(UploadQueue.LIBRARY, "/library2", 4096)
            }
            val saf = async(start = CoroutineStart.UNDISPATCHED) {
                send(UploadQueue.SAF, "/saf-folder1", 64); send(UploadQueue.SAF, "/saf-folder2", 4096)
            }
            assertEquals(listOf("/camera1"), starts.toList())
            release.countDown()
            withTimeout(20_000) { awaitAll(camera, library, saf) }
            assertEquals(listOf("/camera1", "/saf-folder1", "/library1", "/camera2", "/saf-folder2", "/library2"), starts.toList())
            assertEquals(1, peak.get())
        } finally { release.countDown(); server.shutdown() }
    }
}
