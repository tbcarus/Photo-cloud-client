package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import android.content.Context
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import ru.tbcarus.photo_cloud_client.api.UploadSessionService
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.api.models.FilePageDto
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.transfer.*
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PublicationWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val databaseName = "p-${UUID.randomUUID().toString().take(6)}.db"
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer
    private lateinit var accounts: BackupAccountProvider
    private lateinit var automatic: AutomaticBackupNetwork
    private lateinit var upload: ResumableUpload
    private lateinit var api: ApiServiceFactory
    private lateinit var scheduler: PublicationScheduler
    private lateinit var manager: WorkManager
    private val account = BackupAccount("http://test/", "alice")
    private val now = AtomicLong(100_000)
    private val monotonic = AtomicLong()
    private val requests = CopyOnWriteArrayList<Pair<String, Long>>()
    private val checksum = "a".repeat(64)
    private var response: (RecordedRequest) -> MockResponse = { completed(it.path!!.substringAfterLast('/')) }

    @Before fun setup() = runBlocking {
        db = AppDatabase.build(context, databaseName)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request.method!! + " " + request.path!! to now.get()
                    return response(request)
                }
            }
            start()
        }
        accounts = mock(BackupAccountProvider::class.java)
        `when`(accounts.current()).thenReturn(account)
        `when`(accounts.observe()).thenReturn(flowOf(account))
        automatic = mock(AutomaticBackupNetwork::class.java)
        val network = mock(Network::class.java)
        `when`(automatic.current()).thenReturn(network)
        api = mock(ApiServiceFactory::class.java)
        val service = Retrofit.Builder().baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            .addConverterFactory(GsonConverterFactory.create()).build().create(UploadSessionService::class.java)
        `when`(api.authUploadSessionService(account.serverUrl)).thenReturn(service)
        `when`(api.authUploadSessionService(account.serverUrl, network)).thenReturn(service)
        val source = mock(CameraUploadSource::class.java)
        upload = ResumableUpload(db.uploadSessionDao(), db.mediaFileDao(), accounts, api, source, mock(WifiUploadNetwork::class.java))
        upload.automaticBackupNetwork = automatic
        upload.manualJobs = db.manualUploadDao()
        upload.wallTime = { now.get() }
        installReceipt()
        scheduler = PublicationScheduler(context, db.uploadSessionDao(), accounts, automatic)
        scheduler.wallTime = { now.get() }
        scheduler.waitForDeadline = { now.addAndGet(it); monotonic.addAndGet(it); Unit }
        upload.publicationScheduler = scheduler
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
                if (workerClassName == PublicationWorker::class.java.name)
                    PublicationWorker(appContext, workerParameters, scheduler, upload, SyncClock { monotonic.get() }) else null
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build())
        manager = WorkManager.getInstance(context)
    }

    private suspend fun installReceipt() {
        val pause = mock(AutomaticBackupPause::class.java)
        `when`(pause.isPaused()).thenReturn(false)
        upload.publicationReceipt = PublicationReceipt(db, mock(SafUploadSource::class.java), accounts,
            mock(SyncScheduler::class.java), mock(FolderBackupScheduler::class.java), mock(ManualUploadScheduler::class.java),
            pause, automatic, mock(SyncStatusStore::class.java))
    }

    @After fun close() {
        manager.cancelAllWork().result.get()
        server.shutdown()
        db.close()
        context.deleteDatabase(databaseName)
    }

    private suspend fun manual(id: String, due: Long = now.get()): UploadSessionRecord {
        db.manualUploadDao().insert(listOf(ManualUploadJob(id, account.serverUrl, account.accountId,
            "content://missing/$id", "$id.bin", 10, null, 2, 7, false, checksum, id,
            status = ManualUploadJob.RUNNING, operationId = id)))
        return UploadSessionRecord(id, account.serverUrl, account.accountId, "MANUAL", id, "content://missing/$id",
            7, "$id.bin", 10, 2, false, checksum, id, 10, nextPollAt = due, finalizingStartedAt = now.get())
            .also { db.uploadSessionDao().insert(it) }
    }

    private fun completed(id: String, hash: String = checksum) = json("""{"id":"$id","confirmedOffset":10,"state":"COMPLETED","result":{"id":101,"folderId":7,"originalFilename":"$id.bin","size":10,"checksum":"$hash"}}""")
    private fun finalizing(id: String) = json("""{"id":"$id","confirmedOffset":10,"state":"FINALIZING"}""")
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun work() = manager.getWorkInfosForUniqueWork(PublicationScheduler.WORK_NAME).get()

    private suspend fun until(condition: () -> Boolean) = withTimeout(15_000) {
        while (!condition()) delay(10)
    }

    private suspend fun runScheduled() {
        val request = work().single { !it.state.isFinished }
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        driver.setAllConstraintsMet(request.id)
        driver.setInitialDelayMet(request.id)
        until { work().first { it.id == request.id }.state.isFinished }
    }

    @Test fun allDueSessionsRunWithoutLimitAndEmptyQueueDoesNotSchedule() = runBlocking {
        (1..5).forEach { manual("job$it") }
        repeat(5) { scheduler.signal() }
        assertEquals(1, work().size)
        runScheduled()
        assertEquals(5, requests.size)
        assertTrue(requests.all { it.first.startsWith("GET ") })
        assertTrue(db.uploadSessionDao().awaitingPublication(account.serverUrl, account.accountId).isEmpty())
        (1..5).forEach { assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("job$it")!!.status) }
        scheduler.signal()
        assertEquals(1, work().size)
        assertTrue(work().all { it.state == WorkInfo.State.SUCCEEDED })
    }

    @Test fun newEarlierDeadlineUpdatesSameWorkAndKeepsOneSuccessor() = runBlocking {
        manual("late", now.get() + 60_000)
        scheduler.signal()
        val initial = work().single()
        assertEquals(60_000L, initial.initialDelayMillis)
        manual("early")
        repeat(5) { scheduler.signal() }
        assertEquals(initial.id, work().single().id)
        assertEquals(0L, work().single().initialDelayMillis)
        runScheduled()
        assertEquals(listOf("early", "late"), requests.map { it.first.substringAfterLast('/') })
    }

    @Test fun shortTargetsUseSessionOriginAndDelayedWakeDoesNotBurst() = runBlocking {
        manual("slow")
        response = { if (now.get() >= 112_000) completed("slow") else finalizing("slow") }
        scheduler.signal()
        runScheduled()
        assertEquals(listOf(100_000L, 102_000L, 105_000L, 110_000L, 125_000L), requests.map { it.second })
        manual("late")
        now.addAndGet(8_000)
        response = { completed("late") }
        scheduler.signal()
        runScheduled()
        assertEquals(1, requests.count { it.first.endsWith("late") })
    }

    @Test fun manualNetworkDoesNotReleaseAutomaticQueueAndOriginalIsNeverOpened() = runBlocking {
        `when`(automatic.current()).thenReturn(null)
        manual("manual")
        db.uploadSessionDao().insert(UploadSessionRecord("camera", account.serverUrl, account.accountId, "CAMERA",
            "content://missing/camera", "content://missing/camera", 7, "camera.bin", 10, 2, false, checksum,
            "camera", 10, nextPollAt = now.get(), finalizingStartedAt = now.get()))
        scheduler.signal()
        runScheduled()
        assertEquals(listOf("GET /api/v1/upload-sessions/manual"), requests.map { it.first })
        assertNotNull(db.uploadSessionDao().get("camera"))
        assertTrue(work().all { it.state.isFinished })
    }

    @Test fun busyBackoffDoesNotDelayOtherDueSessionAndBudgetCreatesOneContinuation() = runBlocking {
        manual("busy")
        manual("ready")
        response = { request ->
            if (request.path!!.endsWith("busy")) MockResponse().setResponseCode(409).setBody("{\"code\":\"UPLOAD_BUSY\"}")
            else completed("ready").also { monotonic.set(SyncConfig.WORKER_TIME_BUDGET_MS) }
        }
        scheduler.signal()
        runScheduled()
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("ready")!!.status)
        assertEquals(100_000 + WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, db.uploadSessionDao().get("busy")!!.nextPollAt)
        val continuation = work().single { !it.state.isFinished }
        assertEquals(WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, continuation.initialDelayMillis)
        repeat(5) { scheduler.signal() }
        assertEquals(1, work().count { !it.state.isFinished })
    }

    @Test fun recordAddedAfterLastReadBeforeFinishIsNotLost() = runBlocking {
        manual("first")
        val id = UUID.randomUUID()
        assertTrue(scheduler.begin(id))
        db.uploadSessionDao().delete("first")
        assertTrue(scheduler.pending().isEmpty())
        manual("new")
        scheduler.signal()
        assertTrue(work().isEmpty())
        scheduler.finish(id)
        assertEquals(1, work().size)
        runScheduled()
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("new")!!.status)
    }

    @Test fun duplicatePollAndLateReceiptCannotCompleteNewJob() = runBlocking {
        val old = manual("old")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        response = { request -> runBlocking { started.complete(Unit); release.await() }; completed("old") }
        val first = async(Dispatchers.IO) { upload.pollPublication(old.clientRequestId, WorkBudget.UNLIMITED) }
        started.await()
        db.manualUploadDao().setSessionRequestId("old", "new-session")
        val duplicate = async(Dispatchers.IO) { upload.pollPublication(old.clientRequestId, WorkBudget.UNLIMITED) }
        release.complete(Unit)
        first.await(); duplicate.await()
        assertEquals(1, requests.size)
        assertEquals("new-session", db.manualUploadDao().get("old")!!.sessionRequestId)
        assertEquals(ManualUploadJob.RUNNING, db.manualUploadDao().get("old")!!.status)
        assertNull(db.uploadSessionDao().get("old"))
    }

    @Test fun pollDoesNotWaitForAnotherUuidTransferLock() = runBlocking {
        manual("publication")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transmission = launch(Dispatchers.IO) {
            UploadSessionLocks.withSession("long-transfer") { started.complete(Unit); release.await() }
        }
        started.await()
        try {
            assertTrue(withTimeout(10_000) { upload.pollPublication("publication", WorkBudget.UNLIMITED) } is ResumableResult.Complete)
            assertFalse(transmission.isCompleted)
        } finally { release.complete(Unit); transmission.join() }
    }

    @Test fun reservationSurvivesRoomReopenAndCancellation() = runBlocking {
        manual("cancel")
        response = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val poll = launch(Dispatchers.IO) { upload.pollPublication("cancel", WorkBudget.UNLIMITED) }
        until { requests.isNotEmpty() }
        poll.cancelAndJoin()
        assertEquals(102_000L, db.uploadSessionDao().get("cancel")!!.nextPollAt)
        db.close()
        db = AppDatabase.build(context, databaseName)
        assertEquals(102_000L, db.uploadSessionDao().get("cancel")!!.nextPollAt)
        val recovered = PublicationScheduler(context, db.uploadSessionDao(), accounts, automatic)
        recovered.wallTime = { now.get() }
        recovered.signal()
        assertEquals(2_000L, work().single().initialDelayMillis)
    }

    @Test fun savedHandoffSurvivesReopenBeforeWorkWasEnqueued() = runBlocking {
        manual("handoff")
        assertTrue(work().isEmpty())
        db.close()
        db = AppDatabase.build(context, databaseName)
        upload = ResumableUpload(db.uploadSessionDao(), db.mediaFileDao(), accounts, api,
            mock(CameraUploadSource::class.java), mock(WifiUploadNetwork::class.java))
        upload.manualJobs = db.manualUploadDao()
        upload.wallTime = { now.get() }
        installReceipt()
        scheduler = PublicationScheduler(context, db.uploadSessionDao(), accounts, automatic)
        scheduler.wallTime = { now.get() }
        upload.publicationScheduler = scheduler
        // Следующий доступный запуск подхватывает запись, оставшуюся до enqueue.
        upload.recoverPublication()
        assertEquals(0L, work().single().initialDelayMillis)
        runScheduled()
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("handoff")!!.status)
        assertEquals(listOf("GET /api/v1/upload-sessions/handoff"), requests.map { it.first })
    }

    @Test fun missingSessionReconcilesMatchConflictAbsenceAndNetworkFailure() = runBlocking {
        val records = listOf("match", "conflict", "absent", "offline").map { manual(it) }
        response = { MockResponse().setResponseCode(404) }
        var target = ""
        upload.manualRemote = object : TransferRemote(mock(ApiServiceFactory::class.java)) {
            override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> = when (target) {
                "offline" -> RemoteResult.HttpError(503, "offline")
                "absent" -> RemoteResult.Success(FilePageDto())
                else -> RemoteResult.Success(FilePageDto(items = listOf(FileItemDto(id = 101, folderId = 7,
                    originalFilename = "$target.bin", size = 10, checksum = if (target == "match") checksum else "b".repeat(64)))))
            }
            override suspend fun children(folderId: Long) = RemoteResult.Success(emptyList<ru.tbcarus.photo_cloud_client.api.models.FolderDto>())
        }
        records.forEach { target = it.sourceId; upload.pollPublication(it.clientRequestId, WorkBudget.UNLIMITED) }
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("match")!!.status)
        assertEquals(-1L, db.uploadSessionDao().get("conflict")!!.nextPollAt)
        assertEquals(-1L, db.uploadSessionDao().get("absent")!!.nextPollAt)
        assertEquals(130_000L, db.uploadSessionDao().get("offline")!!.nextPollAt)
        assertTrue(db.manualUploadDao().get("conflict")!!.error!!.contains("CONFLICT"))
        assertTrue(db.manualUploadDao().get("absent")!!.error!!.contains("NOT_FOUND"))
        assertTrue(requests.all { it.first.startsWith("GET ") })
    }

    @Test fun invalidReceiptCannotCompleteJobOrDeleteSession() = runBlocking {
        manual("invalid")
        response = { completed("invalid", "b".repeat(64)) }
        assertEquals(ResumableResult.Retry, upload.pollPublication("invalid", WorkBudget.UNLIMITED))
        assertEquals(ManualUploadJob.RUNNING, db.manualUploadDao().get("invalid")!!.status)
        assertEquals(130_000L, db.uploadSessionDao().get("invalid")!!.nextPollAt)
        assertEquals(1, requests.size)
    }

    @Test fun camera404MatchesChecksumUnderAnotherNameWithoutSendingBytes() = runBlocking {
        val local = MediaFile(1, uri = "content://missing/camera", displayName = "camera.bin", relativePath = null,
            mimeType = "image/jpeg", size = 10, createdAt = 1, lastModified = 2, checksum = checksum,
            status = MediaFileStatus.PENDING_UPLOAD)
        db.mediaFileDao().insert(local)
        db.uploadSessionDao().insert(UploadSessionRecord("camera", account.serverUrl, account.accountId, "CAMERA",
            local.uri, local.uri, 7, local.displayName, 10, 2, false, checksum, "camera", 10,
            nextPollAt = now.get(), finalizingStartedAt = now.get()))
        response = { MockResponse().setResponseCode(404) }
        upload.backupRemote = object : FolderBackupRemote(api) {
            override suspend fun files(folderId: Long, page: Int): BackupResult<FilePageDto> {
                assertEquals(7L, folderId)
                assertEquals(0, page)
                return BackupResult.Ok(FilePageDto(items = listOf(FileItemDto(id = 102, folderId = 7,
                    originalFilename = "other-name.jpg", size = 10, checksum = checksum))))
            }
        }
        scheduler.signal()
        runScheduled()
        assertEquals(102L, db.mediaFileDao().getByUri(local.uri)!!.serverFileId)
        assertEquals(MediaFileStatus.SYNCED, db.mediaFileDao().getByUri(local.uri)!!.status)
        assertNull(db.uploadSessionDao().get("camera"))
        assertEquals(listOf("GET /api/v1/upload-sessions/camera"), requests.map { it.first })
    }

    @Test fun expiredRestartsActiveUuidButNeverRevivesCancelledJob() = runBlocking {
        manual("active")
        manual("cancelled")
        db.manualUploadDao().requestCancel("cancelled")
        db.uploadSessionDao().requestCancel("cancelled")
        response = { json("""{"id":"${it.path!!.substringAfterLast('/')}","confirmedOffset":10,"state":"EXPIRED"}""") }
        upload.pollPublication("active", WorkBudget.UNLIMITED)
        upload.pollPublication("cancelled", WorkBudget.UNLIMITED)
        assertNotEquals("active", db.manualUploadDao().get("active")!!.sessionRequestId)
        assertEquals(ManualUploadJob.RUNNING, db.manualUploadDao().get("active")!!.status)
        assertEquals(ManualUploadJob.CANCELLED, db.manualUploadDao().get("cancelled")!!.status)
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())
        assertTrue(requests.all { it.first.startsWith("GET ") })
    }

    @Test fun completedWinsCancelWhileFinalizingWithoutRepeatedDelete() = runBlocking {
        manual("race")
        db.manualUploadDao().requestCancel("race")
        db.uploadSessionDao().requestCancel("race")
        response = { if (now.get() == 100_000L) finalizing("race") else completed("race") }
        assertTrue(upload.pollPublication("race", WorkBudget.UNLIMITED) is ResumableResult.Waiting)
        now.set(102_000)
        assertTrue(upload.pollPublication("race", WorkBudget.UNLIMITED) is ResumableResult.Complete)
        db.manualUploadDao().requestCancel("race")
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("race")!!.status)
        assertTrue(requests.all { it.first.startsWith("GET ") })
    }

    @Test fun failedCommitRollsBackResultAndReopenReplaysOnlyGet() = runBlocking {
        manual("commit")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER stop_commit BEFORE DELETE ON upload_sessions BEGIN SELECT RAISE(ABORT, 'stop'); END")
        assertEquals(ResumableResult.Retry, upload.pollPublication("commit", WorkBudget.UNLIMITED))
        assertEquals(ManualUploadJob.RUNNING, db.manualUploadDao().get("commit")!!.status)
        assertNotNull(db.uploadSessionDao().get("commit"))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER stop_commit")
        db.close()
        db = AppDatabase.build(context, databaseName)
        upload = ResumableUpload(db.uploadSessionDao(), db.mediaFileDao(), accounts, api,
            mock(CameraUploadSource::class.java), mock(WifiUploadNetwork::class.java))
        upload.manualJobs = db.manualUploadDao()
        upload.wallTime = { now.get() }
        installReceipt()
        now.set(130_000)
        assertTrue(upload.pollPublication("commit", WorkBudget.UNLIMITED) is ResumableResult.Complete)
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("commit")!!.status)
        assertNull(db.uploadSessionDao().get("commit"))
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.first.startsWith("GET ") })
    }

    @Test fun earlySignalDuringRunningGetDoesNotCancelIt() = runBlocking {
        manual("running")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        response = { request ->
            if (request.path!!.endsWith("running")) runBlocking { started.complete(Unit); release.await() }
            completed(request.path!!.substringAfterLast('/'))
        }
        scheduler.signal()
        val running = work().single()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(running.id)
        withTimeout(10_000) { started.await() }
        manual("new")
        repeat(5) { scheduler.signal() }
        assertEquals(WorkInfo.State.RUNNING, work().single().state)
        release.complete(Unit)
        until { work().all { it.state.isFinished } }
        assertEquals(2, requests.size)
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("new")!!.status)
        assertEquals(WorkInfo.State.SUCCEEDED, work().single().state)
    }

    @Test fun terminalAutomaticErrorsReturnToExistingQueueHandlersWithoutPublicationLoop() = runBlocking {
        listOf("CAMERA", "SAF").forEach { kind ->
            db.uploadSessionDao().insert(UploadSessionRecord(kind, account.serverUrl, account.accountId, kind,
                kind, "content://missing/$kind", 7, "$kind.bin", 10, 2, false, checksum, kind, 10,
                nextPollAt = now.get(), finalizingStartedAt = now.get()))
        }
        response = {
            val id = it.path!!.substringAfterLast('/')
            val error = if (id == "CAMERA") "CHECKSUM_MISMATCH" else "DESTINATION_UNAVAILABLE"
            json("""{"id":"$id","confirmedOffset":10,"state":"FAILED","error":"$error"}""")
        }
        scheduler.signal()
        runScheduled()
        assertEquals(2, requests.size)
        listOf("CAMERA", "SAF").forEach { id ->
            val saved = db.uploadSessionDao().get(id)!!
            assertEquals(id, saved.serverSessionId)
            assertEquals(0L, saved.nextPollAt)
        }
        assertTrue(work().all { it.state.isFinished })
    }

    @Test fun pausedCameraConfirmsPublicationWithoutStartingAutomaticUpload() = runBlocking {
        val cameraScheduler = mock(SyncScheduler::class.java)
        val pause = mock(AutomaticBackupPause::class.java)
        `when`(pause.isPaused()).thenReturn(true)
        upload.publicationReceipt = PublicationReceipt(db, mock(SafUploadSource::class.java), accounts,
            cameraScheduler, mock(FolderBackupScheduler::class.java), mock(ManualUploadScheduler::class.java),
            pause, automatic, mock(SyncStatusStore::class.java))
        val local = MediaFile(1, uri = "content://missing/camera", displayName = "camera.bin", relativePath = null,
            mimeType = "image/jpeg", size = 10, createdAt = 1, lastModified = 2, checksum = checksum,
            status = MediaFileStatus.PENDING_UPLOAD)
        db.mediaFileDao().insert(local)
        db.uploadSessionDao().insert(UploadSessionRecord("camera", account.serverUrl, account.accountId, "CAMERA",
            local.uri, local.uri, 7, local.displayName, 10, 2, false, checksum, "camera", 10,
            nextPollAt = now.get(), finalizingStartedAt = now.get()))
        scheduler.signal()
        runScheduled()
        assertEquals(MediaFileStatus.SYNCED, db.mediaFileDao().getByUri(local.uri)!!.status)
        assertEquals(101L, db.mediaFileDao().getByUri(local.uri)!!.serverFileId)
        verify(cameraScheduler, never()).signalUpload()
        assertEquals(1, requests.size)
    }

    @Test fun twoSafSourcesKeepVersionsAcross404AndUnavailableOriginal() = runBlocking {
        val trees = listOf(FakeTree(context, "one"), FakeTree(context, "two"))
        val documents = object : LocalDocuments(context) {
            override fun documentUri(treeUri: android.net.Uri, documentId: String): android.net.Uri =
                trees.single { it.treeUri == treeUri }.documentUri(treeUri, documentId)
            override fun stat(treeUri: android.net.Uri, documentId: String): DocumentRow? =
                if (treeUri == trees.first().treeUri) null else trees.last().stat(treeUri, documentId)
            override fun open(uri: android.net.Uri): java.io.InputStream = error("GET must not open original")
        }
        val adapter = SafUploadSource(db.backupSourceDao(), db.backupTreeDao(), documents, FakeAccess(context), db)
        upload.safSource = adapter
        val pause = mock(AutomaticBackupPause::class.java)
        `when`(pause.isPaused()).thenReturn(true)
        upload.publicationReceipt = PublicationReceipt(db, adapter, accounts, mock(SyncScheduler::class.java),
            mock(FolderBackupScheduler::class.java), mock(ManualUploadScheduler::class.java), pause, automatic,
            mock(SyncStatusStore::class.java))
        val fileIds = trees.mapIndexed { index, tree ->
            val id = "saf$index"
            val node = tree.file("$id.bin", "0123456789", 2)
            val sourceId = db.backupSourceDao().insert(BackupSource(sourceUuid = id, treeUri = tree.treeUri.toString(),
                localName = id, serverName = id, serverRootFolderId = 7, serverUrl = account.serverUrl,
                accountId = account.accountId, registrationState = RegistrationState.ACTIVE, registrationError = null,
                accessState = SourceAccess.AVAILABLE, createdAt = 1))
            val folderId = db.backupTreeDao().insertFolder(BackupFolder(sourceId = sourceId, parentId = null, name = id,
                relativePath = "", documentId = tree.rootId, serverFolderId = 7, problem = null, seenGeneration = 1, listedGeneration = 1))
            val fileId = db.backupTreeDao().insertFile(BackupFile(sourceId = sourceId, folderId = folderId,
                name = node.name, relativePath = node.name, documentId = node.id, mimeType = "application/octet-stream",
                size = 10, lastModified = 2, checksum = checksum, serverFileId = null, syncedChecksum = null,
                status = BackupFileStatus.PENDING, failureReason = null, lastFailureAt = null, seenGeneration = 1, missingSince = null))
            db.uploadSessionDao().insert(UploadSessionRecord(id, account.serverUrl, account.accountId, "SAF", fileId.toString(),
                documents.documentUri(tree.treeUri, node.id).toString(), 7, node.name, 10, 2, false, checksum, id, 10,
                backupSource = id, nextPollAt = now.get(), finalizingStartedAt = now.get()))
            fileId
        }
        // Новая локальная версия второго источника не получает статус SYNCED от старой квитанции.
        val changed = db.backupTreeDao().file(fileIds.last())!!
        db.backupTreeDao().updateFile(changed.copy(lastModified = 3, checksum = "b".repeat(64)))
        val beforeReceipt = fileIds.map { db.backupTreeDao().file(it)!! }
        response = { if (it.path!!.endsWith("saf0")) MockResponse().setResponseCode(404) else completed("saf1") }
        upload.backupRemote = object : FolderBackupRemote(api) {
            override suspend fun files(folderId: Long, page: Int) = BackupResult.Ok(FilePageDto(items =
                listOf(FileItemDto(id = 101, folderId = 7, originalFilename = "saf0.bin", size = 10, checksum = checksum))))
        }
        scheduler.signal()
        runScheduled()
        assertEquals(2, requests.size)
        beforeReceipt.forEach { assertFalse(db.backupTreeDao().requeueIfUnchanged(it)) }
        fileIds.forEach { id ->
            val file = db.backupTreeDao().file(id)!!
            assertEquals(101L, file.serverFileId)
            assertEquals(checksum, file.syncedChecksum)
            assertEquals(BackupFileStatus.PENDING, file.status)
        }
        assertEquals("b".repeat(64), db.backupTreeDao().file(fileIds.last())!!.checksum)
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())
    }
    @Test fun secondPublicationFreesGlobalAdmissionWhileFirstStillWaits() = runBlocking {
        manual("first", now.get() + 1_000_000)
        manual("second")
        val admission = UploadAdmission(db.uploadSessionDao())
        assertNull(admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED))
        scheduler.signal()
        runScheduled()
        assertEquals(1, db.uploadSessionDao().countActivePublications())
        assertNotNull(db.uploadSessionDao().get("first"))
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("second")!!.status)
        admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED)!!.release()
        assertEquals(listOf("GET /api/v1/upload-sessions/second"), requests.map { it.first })
    }

    @Test fun publicationWorkerFinishesBeforeLongPatchBarrierIsReleased() = runBlocking {
        manual("pending")
        val admission = UploadAdmission(db.uploadSessionDao())
        val lease = admission.acquire(UploadQueue.CAMERA, WorkBudget.UNLIMITED)!!
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        response = {
            if (it.method == "PATCH") {
                entered.countDown()
                check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
                MockResponse().setResponseCode(204)
            } else completed("pending")
        }
        val patch = async(Dispatchers.IO) {
            val body = okhttp3.RequestBody.create(null, ByteArray(4096))
            OkHttpClient().newCall(okhttp3.Request.Builder().url(server.url("/long-video"))
                .patch(body).build()).execute().use { assertEquals(204, it.code) }
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, java.util.concurrent.TimeUnit.SECONDS) })
            scheduler.signal()
            runScheduled()
            assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("pending")!!.status)
            assertFalse(patch.isCompleted)
            assertEquals(listOf("PATCH /long-video", "GET /api/v1/upload-sessions/pending"), requests.map { it.first })
        } finally { release.countDown(); patch.await(); lease.release() }
    }

    @Test fun twoMissingPublicationsReleaseFifoAndDeferredNetworkErrorDoesNotReactivate() = runBlocking {
        manual("missing1"); manual("missing2")
        response = { MockResponse().setResponseCode(404) }
        var offline = false
        upload.manualRemote = object : TransferRemote(mock(ApiServiceFactory::class.java)) {
            override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> =
                if (offline) RemoteResult.HttpError(503, "offline") else RemoteResult.Success(FilePageDto())
            override suspend fun children(folderId: Long) = RemoteResult.Success(emptyList<ru.tbcarus.photo_cloud_client.api.models.FolderDto>())
        }
        upload.pollPublication("missing1", WorkBudget.UNLIMITED)
        upload.pollPublication("missing2", WorkBudget.UNLIMITED)
        db.manualUploadDao().insert(listOf(ManualUploadJob("third", account.serverUrl, account.accountId,
            "content://third", "third.bin", 2, null, 2, 7, false, checksum, createdAt = Long.MAX_VALUE, operationId = "third")))
        assertEquals("third", db.manualUploadDao().next(account.serverUrl, account.accountId)!!.id)
        assertEquals(0, db.uploadSessionDao().countActivePublications())
        offline = true
        upload.reconcileDeferred("MANUAL", WorkBudget.UNLIMITED)
        upload.retryUnresolved("missing1")
        assertEquals(0, db.uploadSessionDao().countActivePublications())
        assertEquals(PublicationState.DEFERRED, db.uploadSessionDao().get("missing1")!!.nextPollAt)
        assertEquals("missing1", db.manualUploadDao().get("missing1")!!.sessionRequestId)
        assertTrue(requests.all { it.first.startsWith("GET ") })
    }

    @Test fun explicitRetryChecksEveryPageAndSourceBeforeRequeueOrLateReceipt() = runBlocking {
        val record = manual("retry")
        response = { MockResponse().setResponseCode(404) }
        var late = false
        var conflict = false
        val pages = mutableListOf<Int>()
        upload.manualRemote = object : TransferRemote(mock(ApiServiceFactory::class.java)) {
            override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> {
                pages += page
                return RemoteResult.Success(FilePageDto(items = if (page == 1 && (late || conflict)) listOf(
                    FileItemDto(id = 123, folderId = 7, originalFilename = "retry.bin", size = 10,
                        checksum = if (conflict) "b".repeat(64) else checksum)) else emptyList(), hasNext = page == 0))
            }
            override suspend fun children(folderId: Long) = RemoteResult.Success(emptyList<ru.tbcarus.photo_cloud_client.api.models.FolderDto>())
        }
        upload.manualSource = mock(ManualUploadSource::class.java)
        `when`(upload.manualSource.currentState(record.copy(nextPollAt = PublicationState.DEFERRED)))
            .thenReturn(CameraSourceState.Current)
        upload.pollPublication("retry", WorkBudget.UNLIMITED)
        val deferred = db.uploadSessionDao().get("retry")!!
        `when`(upload.manualSource.currentState(deferred)).thenReturn(CameraSourceState.Current)
        assertEquals(listOf(0, 1), pages)
        conflict = true
        assertTrue(upload.retryUnresolved("retry") is ResumableResult.Waiting)
        assertNotNull(db.uploadSessionDao().get("retry"))
        assertEquals(ManualUploadJob.FAILED, db.manualUploadDao().get("retry")!!.status)
        conflict = false
        assertEquals(ResumableResult.Progress, upload.retryUnresolved("retry"))
        assertNull(db.uploadSessionDao().get("retry"))
        assertEquals(ManualUploadJob.QUEUED, db.manualUploadDao().get("retry")!!.status)
        assertNull(db.manualUploadDao().get("retry")!!.sessionRequestId)
        // Повтор ещё одного спорного UUID найдёт позднюю копию без открытия источника.
        db.manualUploadDao().markVerifying("retry")
        db.manualUploadDao().setChecksum("retry", checksum)
        db.manualUploadDao().setStatus("retry", ManualUploadJob.RUNNING)
        db.manualUploadDao().setSessionRequestId("retry", "late")
        db.uploadSessionDao().insert(deferred.copy(clientRequestId = "late", serverSessionId = "late"))
        late = true
        assertTrue(upload.retryUnresolved("late") is ResumableResult.Complete)
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("retry")!!.status)
        assertTrue(requests.all { it.first.startsWith("GET ") })
    }

}
