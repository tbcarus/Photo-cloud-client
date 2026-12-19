package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import android.net.Network
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import ru.tbcarus.photo_cloud_client.api.UploadSessionService
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.backup.BackupFile
import ru.tbcarus.photo_cloud_client.backup.BackupFileStatus
import ru.tbcarus.photo_cloud_client.backup.BackupFolder
import ru.tbcarus.photo_cloud_client.backup.BackupSource
import ru.tbcarus.photo_cloud_client.backup.FakeAccess
import ru.tbcarus.photo_cloud_client.backup.FakeTree
import ru.tbcarus.photo_cloud_client.backup.RegistrationState
import ru.tbcarus.photo_cloud_client.backup.SafUploadSource
import ru.tbcarus.photo_cloud_client.backup.SourceAccess
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.transfer.LocalDocuments
import ru.tbcarus.photo_cloud_client.transfer.LocalFile
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadJob
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadSource
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ResumableUploadTest {
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer
    private lateinit var api: ApiServiceFactory
    private lateinit var accounts: BackupAccountProvider
    private var onPatch: () -> Unit = {}
    private lateinit var uploader: ResumableUpload
    private var account = BackupAccount("http://localhost/", "user-1")
    private var checksum = "a".repeat(64)
    private var receivedDigest: java.security.MessageDigest? = null
    private val sessionId = UUID.randomUUID().toString()
    private val offset = AtomicLong()
    private val patches = mutableListOf<Int>()
    private val createIds = mutableListOf<String>()
    private val backupSources = mutableListOf<String?>()
    private val capturedDates = mutableListOf<String?>()
    private val openedOffsets = mutableListOf<Long>()
    private val creates = AtomicInteger()
    private val completes = AtomicInteger()
    private val cancels = AtomicInteger()
    private val clockMs = AtomicLong()
    private var advanceClockAfterPatch = false
    private var advanceClockAfterGet = false
    private var sourceState: CameraSourceState = CameraSourceState.Current
    private var holdGet = false
    private val getStarted = CountDownLatch(1)
    private lateinit var wifi: WifiUploadNetwork
    private lateinit var safTree: FakeTree
    private lateinit var safAccess: FakeAccess
    private var safSourceId = 0L
    private var loseCreate = false
    private var losePatch = false
    private var loseComplete = false
    private var challengePatch = false
    private var completed = false
    private var finalizing = false
    private var bytes = ByteArray(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt() + 3) { (it % 251).toByte() }

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = respond(request)
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        val service = Retrofit.Builder().baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().retryOnConnectionFailure(false).authenticator { _, response ->
                if (response.request.header("Authorization") != null) null
                else response.request.newBuilder().header("Authorization", "Bearer refreshed").build()
            }.build())
            .addConverterFactory(GsonConverterFactory.create())
            .build().create(UploadSessionService::class.java)
        api = mock(ApiServiceFactory::class.java)
        val network = mock(Network::class.java)
        `when`(api.authUploadSessionService(account.serverUrl, network)).thenReturn(service)
        `when`(api.authUploadSessionService(account.serverUrl)).thenReturn(service)
        wifi = mock(WifiUploadNetwork::class.java)
        `when`(wifi.current()).thenReturn(network)
        accounts = mock(BackupAccountProvider::class.java)
        runBlocking { `when`(accounts.current()).thenReturn(account) }
        val source = object : CameraUploadSource(context, mock(MediaStreamOpener::class.java)) {
            override fun originalMode() = false
            override fun state(record: UploadSessionRecord) = sourceState
            override fun open(record: UploadSessionRecord, offset: Long): InputStream {
                openedOffsets.add(offset)
                val start = offset.toInt()
                return ByteArrayInputStream(bytes, start, bytes.size - start)
            }
        }
        uploader = ResumableUpload(db.uploadSessionDao(), db.mediaFileDao(), accounts, api, source, wifi)
    }

    @After fun tearDown() {
        server.shutdown()
        while (server.takeRequest(1, TimeUnit.MILLISECONDS) != null) { }
        db.close()
        bytes = ByteArray(0)
    }

    private suspend fun pauseControl(): AutomaticBackupPause {
        val pause = AutomaticBackupPause(ru.tbcarus.photo_cloud_client.core.server.ServerPreferences(ApplicationProvider.getApplicationContext()))
        pause.setPaused(false)
        uploader.backupPause = pause
        return pause
    }

    @Test fun userPauseBetweenBlocksFinishesWholeCameraFileAndBlocksNextRun() = runBlocking {
        val pause = pauseControl()
        onPatch = { runBlocking { pause.setPaused(true) } }
        assertTrue(uploader.camera(file(), 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertTrue(completes.get() > 0)
        val count = server.requestCount
        uploader.camera(file().copy(uri = "content://media/43", mediaStoreId = 43), 7, WorkBudget.UNLIMITED) { false }
        assertEquals(count, server.requestCount)
    }

    @Test fun userPauseBetweenBlocksFinishesWholeSafFile() = runBlocking {
        val pause = pauseControl()
        val file = safFile()
        onPatch = { runBlocking { pause.setPaused(true) } }
        assertTrue(uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertTrue(completes.get() > 0)
    }

    @Test fun userPauseAndLostNetworkKeepConfirmedOffsetUntilResume() = runBlocking {
        val pause = pauseControl()
        onPatch = {
            runBlocking { pause.setPaused(true) }
            `when`(wifi.current()).thenReturn(null)
        }
        assertEquals(ResumableResult.Progress, uploader.camera(file(), 7, WorkBudget.UNLIMITED) { false })
        val saved = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        assertEquals(SyncConfig.RESUMABLE_CHUNK_BYTES, saved.confirmedOffset)
        val count = server.requestCount
        uploader.camera(file(), 7, WorkBudget.UNLIMITED) { false }
        assertEquals(count, server.requestCount)
        assertEquals(saved, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single())
    }

    @Test fun preparedFolderUsesManualQueueForActualFileOver50MiBAndRejectsOver20GiB() = runBlocking {
        bytes = ByteArray(SyncConfig.MULTIPART_MAX_BYTES.toInt() + 3) { (it % 251).toByte() }
        checksum = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        receivedDigest = java.security.MessageDigest.getInstance("SHA-256")
        val tree = Uri.parse("content://manual/tree/trip")
        val docs = object : LocalDocuments(ApplicationProvider.getApplicationContext()) {
            override fun persistRead(uri: Uri) = Unit
            override fun hasPersistedRead(uri: Uri) = true
            override fun treeName(treeUri: Uri) = "Trip"
            override fun children(treeUri: Uri, parentId: String) = listOf(
                ru.tbcarus.photo_cloud_client.transfer.DocumentRow("large", "large.bin", "application/octet-stream", bytes.size.toLong(), 0, 2),
                ru.tbcarus.photo_cloud_client.transfer.DocumentRow("huge", "huge.bin", "application/octet-stream", SyncConfig.RESUMABLE_MAX_BYTES + 1, 0, 2))
            override fun describe(uri: Uri) = if (uri.lastPathSegment == "huge")
                LocalFile(uri, "huge.bin", SyncConfig.RESUMABLE_MAX_BYTES + 1, "application/octet-stream")
                else LocalFile(uri, "large.bin", bytes.size.toLong(), "application/octet-stream")
            override fun lastModified(uri: Uri): Long? = 2
            override fun open(uri: Uri): InputStream {
                check(uri.lastPathSegment != "huge")
                return ByteArrayInputStream(bytes)
            }
            override fun openAt(uri: Uri, offset: Long): InputStream {
                check(uri.lastPathSegment != "huge")
                openedOffsets += offset
                return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
            }
        }
        val remote = object : ru.tbcarus.photo_cloud_client.transfer.TransferRemote(api) {
            override suspend fun root() = ru.tbcarus.photo_cloud_client.transfer.RemoteResult.Success(
                ru.tbcarus.photo_cloud_client.api.models.FolderDto(1, null, "Root", "ROOT"))
            override suspend fun children(folderId: Long) = ru.tbcarus.photo_cloud_client.transfer.RemoteResult.Success(
                if (folderId == 1L) listOf(ru.tbcarus.photo_cloud_client.api.models.FolderDto(7, 1, "Trip", "USER")) else emptyList())
            override suspend fun files(folderId: Long, page: Int) = ru.tbcarus.photo_cloud_client.transfer.RemoteResult.Success(
                ru.tbcarus.photo_cloud_client.api.models.FilePageDto())
        }
        `when`(accounts.observe()).thenReturn(kotlinx.coroutines.flow.flowOf(account))
        uploader.manualSource = ManualUploadSource(docs)
        uploader.manualJobs = db.manualUploadDao()
        val scheduler = mock(ru.tbcarus.photo_cloud_client.transfer.ManualUploadScheduler::class.java)
        val queue = ru.tbcarus.photo_cloud_client.transfer.ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote,
            uploader, scheduler, db.folderUploadDao())
        val preparation = ru.tbcarus.photo_cloud_client.transfer.FolderUploadPreparer(db.folderUploadDao(), accounts, docs,
            remote, queue, scheduler, ru.tbcarus.photo_cloud_client.transfer.TransferControl())
        val id = preparation.enqueue(ru.tbcarus.photo_cloud_client.transfer.UploadDestination(1, true, "Root", listOf(1)), tree)
        assertEquals(false, preparation.run(WorkBudget.UNLIMITED))
        org.mockito.Mockito.clearInvocations(wifi)
        assertEquals(false, queue.run(WorkBudget.UNLIMITED))
        val jobs = db.manualUploadDao().operation(account.serverUrl, account.accountId, id)
        assertEquals(ManualUploadJob.COMPLETED, jobs[0].status)
        assertEquals(ManualUploadJob.FAILED, jobs[1].status)
        assertTrue(jobs[1].error!!.contains("FILE_TOO_LARGE"))
        assertEquals(bytes.size.toLong(), offset.get())
        assertEquals(checksum, receivedDigest!!.digest().joinToString("") { "%02x".format(it) })
        assertEquals(1, creates.get())
        org.mockito.Mockito.verify(wifi, org.mockito.Mockito.never()).current()
        Unit
    }

    @Test fun lostPatchAndCompleteResponsesResumeFromServerOffset() = runBlocking {
        losePatch = true
        loseComplete = true
        val file = file()
        val result = uploader.camera(file, 7, WorkBudget.UNLIMITED) { false }
        assertTrue("result=$result patches=$patches offset=${offset.get()} completes=${completes.get()}", result is ResumableResult.Complete)
        assertEquals(101L, (result as ResumableResult.Complete).file.id)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertEquals(bytes.size.toLong(), offset.get())
        assertEquals(bytes.size.toLong(), db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().confirmedOffset)
    }

    @Test fun videoUsesSameResumableProtocolAndKeepsCollectionInSession() = runBlocking {
        val video = file().copy(
            uri = "content://media/external/video/media/42", displayName = "video.mp4",
            mimeType = "video/mp4", collection = MediaCollection.VIDEO
        )

        assertTrue(uploader.camera(video, 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        // Успешная сессия остаётся до подтверждения обработки результата Загрузчиком.
        assertEquals(MediaCollection.VIDEO,
            db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().collection)
    }

    @Test fun videoLostCreateReusesFrozenDateEvenIfMediaStoreDateChanges() = runBlocking {
        loseCreate = true
        val video = file().copy(uri = "content://media/external/video/media/42", displayName = "video.mp4",
            mimeType = "video/mp4", collection = MediaCollection.VIDEO, dateTaken = 1_704_067_200_123L)
        assertEquals(ResumableResult.Retry, uploader.camera(video, 7, WorkBudget.UNLIMITED) { false })
        val saved = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        assertEquals("2024-01-01T00:00:00.123Z", saved.capturedAt)
        assertTrue(uploader.camera(video.copy(dateTaken = 1_704_067_201_000L), 7,
            WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(listOf(saved.clientRequestId, saved.clientRequestId), createIds)
        assertEquals(listOf(saved.capturedAt, saved.capturedAt), capturedDates)
    }

    @Test fun lostCreateResponseReusesPersistedRequestId() = runBlocking {
        loseCreate = true
        val file = file()
        assertEquals(ResumableResult.Retry, uploader.camera(file, 7, WorkBudget.UNLIMITED) { false })
        val stored = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        assertEquals(null, stored.serverSessionId)
        assertTrue(uploader.camera(file, 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertTrue(creates.get() >= 2)
        assertEquals(stored.clientRequestId, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().clientRequestId)
    }

    @Test fun manualAddressChangeRestoresOffsetWithoutNewSession() = runBlocking {
        val uri = Uri.parse("content://manual/file")
        val docs = object : LocalDocuments(ApplicationProvider.getApplicationContext()) {
            override fun hasPersistedRead(uri: Uri) = true
            override fun describe(uri: Uri) = LocalFile(uri, "manual.bin", bytes.size.toLong(), "application/octet-stream")
            override fun lastModified(uri: Uri): Long? = 2
            override fun openAt(uri: Uri, offset: Long): InputStream {
                openedOffsets += offset
                return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
            }
        }
        uploader.manualSource = ManualUploadSource(docs)
        val requestId = UUID.randomUUID().toString()
        val job = ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
            uri.toString(), "manual.bin", bytes.size.toLong(), "application/octet-stream", 2, 7, false,
            checksum, requestId, status = ManualUploadJob.RUNNING, operationId = java.util.UUID.randomUUID().toString())
        db.manualUploadDao().insert(listOf(job))
        advanceClockAfterPatch = true
        assertEquals(ResumableResult.Progress, uploader.manual(job, WorkBudget(SyncClock { clockMs.get() }, 1), { false },
            { db.manualUploadDao().setOffset(job.id, it) }))
        moveAddress()
        val moved = db.manualUploadDao().get(job.id)!!
        assertEquals(requestId, moved.sessionRequestId)
        assertEquals(SyncConfig.RESUMABLE_CHUNK_BYTES, moved.confirmedOffset)
        assertTrue(uploader.manual(moved, WorkBudget.UNLIMITED, { false }, {}) is ResumableResult.Complete)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertEquals(listOf(requestId), createIds)
    }

    @Test fun manualLostCreatePatchAndCompleteReuseSameSession() = runBlocking {
        val uri = Uri.parse("content://manual/file")
        val docs = object : LocalDocuments(ApplicationProvider.getApplicationContext()) {
            override fun hasPersistedRead(uri: Uri) = true
            override fun describe(uri: Uri) = LocalFile(uri, "manual.bin", bytes.size.toLong(), "application/octet-stream")
            override fun lastModified(uri: Uri): Long? = 2
            override fun openAt(uri: Uri, offset: Long): InputStream {
                openedOffsets += offset
                return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
            }
        }
        uploader.manualSource = ManualUploadSource(docs)
        val requestId = UUID.randomUUID().toString()
        val job = ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
            uri.toString(), "manual.bin", bytes.size.toLong(), "application/octet-stream", 2, 7, false,
            checksum, requestId, status = ManualUploadJob.RUNNING, operationId = java.util.UUID.randomUUID().toString())
        pauseControl().setPaused(true)
        loseCreate = true
        assertEquals(ResumableResult.Retry, uploader.manual(job, WorkBudget.UNLIMITED, { false }, { }))
        losePatch = true
        loseComplete = true
        val offsets = mutableListOf<Long>()
        assertTrue(uploader.manual(job, WorkBudget.UNLIMITED, { false }, { offsets += it }) is ResumableResult.Complete)
        assertEquals(1, createIds.distinct().size)
        assertEquals(requestId, createIds.first())
        assertEquals(bytes.size.toLong(), offsets.last())
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
    }

    @Test fun manualCancelAfterServerCompletionReturnsPublishedFile() = runBlocking {
        completed = true
        val requestId = UUID.randomUUID().toString()
        db.uploadSessionDao().insert(UploadSessionRecord(requestId, account.serverUrl, account.accountId,
            "MANUAL", "job-1", "content://manual/file", 7, "manual.bin", bytes.size.toLong(), 2,
            false, checksum, sessionId))
        val result = uploader.cancelManual(requestId)
        assertTrue(result is ResumableResult.Complete)
        assertEquals(101L, (result as ResumableResult.Complete).file.id)
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())
    }

    @Test fun budgetStopsAfterConfirmedBlockAndNextRunUsesOffset() = runBlocking {
        advanceClockAfterPatch = true
        val file = file()
        val budget = WorkBudget(SyncClock { clockMs.get() }, 1)
        assertEquals(ResumableResult.Progress, uploader.camera(file, 7, budget) { false })
        assertEquals(SyncConfig.RESUMABLE_CHUNK_BYTES, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().confirmedOffset)
        assertTrue(uploader.camera(file, 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
    }

    @Test fun budgetExhaustedDuringGetDoesNotStartNextBlock() = runBlocking {
        db.uploadSessionDao().insert(UploadSessionRecord(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
            "CAMERA", "content://media/42", "content://media/42", 7, "photo.jpg", bytes.size.toLong(), 2,
            false, checksum, sessionId))
        advanceClockAfterGet = true
        val budget = WorkBudget(SyncClock { clockMs.get() }, 1)
        assertEquals(ResumableResult.Retry, uploader.camera(file(), 7, budget) { false })
        assertEquals(emptyList<Int>(), patches)
    }

    @Test fun confirmedRemoteProgressAfterRestartAvoidsBackoff() = runBlocking {
        db.uploadSessionDao().insert(UploadSessionRecord(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
            "CAMERA", "content://media/42", "content://media/42", 7, "photo.jpg", bytes.size.toLong(), 2,
            false, checksum, sessionId))
        offset.set(SyncConfig.RESUMABLE_CHUNK_BYTES)
        advanceClockAfterGet = true
        val budget = WorkBudget(SyncClock { clockMs.get() }, 1)
        assertEquals(ResumableResult.Progress, uploader.camera(file(), 7, budget) { false })
        assertEquals(emptyList<Int>(), patches)
        assertEquals(offset.get(), db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().confirmedOffset)
    }

    @Test fun changedSourceCancelsSessionBeforeFurtherTransfer() = runBlocking {
        advanceClockAfterPatch = true
        val file = file()
        uploader.camera(file, 7, WorkBudget(SyncClock { clockMs.get() }, 1)) { false }
        sourceState = CameraSourceState.Changed
        assertEquals(ResumableResult.SourceChanged, uploader.camera(file, 7, WorkBudget.UNLIMITED) { false })
        assertEquals(1, cancels.get())
        assertEquals(emptyList<UploadSessionRecord>(), db.uploadSessionDao().forAccount(account.serverUrl, account.accountId))
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt()), patches)
    }

    @Test fun noWifiKeepsRequestIdWithoutSendingBytes() = runBlocking {
        `when`(wifi.current()).thenReturn(null)
        assertEquals(ResumableResult.Retry, uploader.camera(file(), 7, WorkBudget.UNLIMITED) { false })
        assertEquals(0, creates.get())
        assertEquals(0, patches.size)
        assertEquals(1, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).size)
    }

    @Test fun missingCameraRowDoesNotDiscardSessionBeforeServerCancel() = runBlocking {
        val record = UploadSessionRecord(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
            "CAMERA", "42", "content://media/42", 7, "photo.jpg", bytes.size.toLong(), 2,
            false, checksum, sessionId)
        db.uploadSessionDao().insert(record)
        assertTrue(uploader.cleanupOrphans())
        assertEquals(1, cancels.get())
        assertEquals(emptyList<UploadSessionRecord>(), db.uploadSessionDao().forAccount(account.serverUrl, account.accountId))
    }

    @Test fun patchBodyReopensAtSameOffsetAfterAuthenticationChallenge() = runBlocking {
        challengePatch = true
        assertTrue(uploader.camera(file(), 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(2, openedOffsets.count { it == 0L })
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
    }

    @Test fun stoppingCoroutineCancelsBlockingHttpAndKeepsSession() = runBlocking {
        holdGet = true
        val job = launch(Dispatchers.IO) { uploader.camera(file(), 7, WorkBudget.UNLIMITED) { false } }
        assertTrue(withContext(Dispatchers.IO) { getStarted.await(5, TimeUnit.SECONDS) })
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(1, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).size)
    }

    @Test fun safNonSeekableResumesLostCreatePatchAndCompleteWithoutRepeatingBytes() = runBlocking {
        val file = safFile()
        safTree.nonSeekable = true
        loseCreate = true
        assertEquals(ResumableResult.Retry, uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { false })
        val saved = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        losePatch = true
        loseComplete = true
        assertTrue(uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(listOf(saved.clientRequestId, saved.clientRequestId), createIds)
        assertEquals(listOf("source-uuid", "source-uuid"), backupSources)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertEquals(listOf(0L, SyncConfig.RESUMABLE_CHUNK_BYTES), safTree.openedOffsets)
    }

    @Test fun safUnavailableRetainsSessionButConfirmedChangeAndDisableCancelIt() = runBlocking {
        val file = safFile()
        advanceClockAfterPatch = true
        assertEquals(ResumableResult.Progress, uploader.saf(file, "source-uuid", safUri(file), 7,
            WorkBudget(SyncClock { clockMs.get() }, 1)) { false })
        val requestId = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().clientRequestId
        safAccess.states[safTree.treeUri] = SourceAccess.PERMISSION_LOST
        assertTrue(uploader.cleanupSaf())
        assertEquals(requestId, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single().clientRequestId)
        assertEquals(0, cancels.get())
        safAccess.states.clear()
        safTree.at("large.bin").sizeUnknown = true
        assertTrue(uploader.cleanupSaf())
        assertEquals(0, cancels.get())
        safTree.at("large.bin").sizeUnknown = false
        safTree.at("large.bin").lastModified = null
        assertTrue(uploader.cleanupSaf())
        assertEquals(0, cancels.get())
        safTree.at("large.bin").lastModified = 1
        db.backupTreeDao().updateFile(file.copy(size = null, lastModified = null))
        assertTrue(uploader.cleanupSaf())
        assertEquals(0, cancels.get())
        db.backupTreeDao().updateFile(file)
        safTree.at("large.bin").lastModified = 2
        assertTrue(uploader.cleanupSaf())
        assertEquals(1, cancels.get())
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())

        clockMs.set(0)
        advanceClockAfterPatch = false
        offset.set(0)
        completed = false
        safTree.at("large.bin").lastModified = 1
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget(SyncClock { clockMs.get() }, 1)) { true }
        db.backupSourceDao().markRemoteDisabled(safSourceId, "disabled")
        assertTrue(uploader.cleanupSaf())
        assertEquals(2, cancels.get())
    }

    @Test fun safMissingDocumentCancelsOnlyAfterCompleteScan() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        safTree.remove("large.bin")
        assertTrue(uploader.cleanupSaf())
        assertEquals(0, cancels.get())
        assertEquals(1, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).size)

        db.backupTreeDao().markMissing(safSourceId, 2, 1234)
        assertTrue(uploader.cleanupSaf())
        assertEquals(1, cancels.get())
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())
    }

    @Test fun safCompletedCancellationSavesOldVersionBeforeDeletingSession() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        // Server успел завершить передачу, а Room ещё не получила квитанцию.
        completed = true
        offset.set(bytes.size.toLong())
        safTree.at("large.bin").lastModified = 2
        db.backupTreeDao().updateFile(file.copy(lastModified = 2, checksum = "b".repeat(64)))
        assertTrue(uploader.cleanupSaf())
        val linked = db.backupTreeDao().file(file.id)!!
        assertEquals(101L, linked.serverFileId)
        assertEquals(checksum, linked.syncedChecksum)
        assertEquals("b".repeat(64), linked.checksum)
        assertEquals(BackupFileStatus.PENDING, linked.status)
        assertEquals(1, cancels.get())
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())
        assertTrue(uploader.cleanupSaf())
        assertEquals(1, cancels.get())
        assertTrue(patches.isEmpty())
    }

    @Test fun safReceiptCommitIsAtomicAndReplayAfterArchiveDoesNotRelink() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        val record = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        val receipt = FileItemDto(101, 7, "large.bin", size = bytes.size.toLong(), checksum = checksum)
        // Сбой между UPDATE BackupFile и DELETE upload_sessions должен откатить обе записи.
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_receipt BEFORE DELETE ON upload_sessions BEGIN SELECT RAISE(ABORT, 'process interrupted'); END")
        var interrupted = false
        try { uploader.safSource.published(record, receipt) } catch (_: android.database.sqlite.SQLiteException) { interrupted = true }
        assertTrue(interrupted)
        assertEquals(null, db.backupTreeDao().file(file.id)!!.serverFileId)
        assertEquals(record, db.uploadSessionDao().get(record.clientRequestId))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_receipt")
        val restarted = SafUploadSource(db.backupSourceDao(), db.backupTreeDao(), safTree, safAccess, db)
        assertTrue(restarted.published(record, receipt))
        assertEquals(101L, db.backupTreeDao().file(file.id)!!.serverFileId)
        assertEquals(null, db.uploadSessionDao().get(record.clientRequestId))
        val archived = file.copy(status = BackupFileStatus.ARCHIVED, archiveFileId = 101,
            archiveChecksum = checksum, archiveName = "large_old.bin")
        db.backupTreeDao().updateFile(archived)
        assertTrue(restarted.published(record, receipt))
        assertEquals(archived, db.backupTreeDao().file(file.id))
    }

    @Test fun safReceiptWithWrongVersionOrDestinationIsNotAssigned() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        val record = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        val wrong = FileItemDto(101, 99, "large.bin", size = bytes.size.toLong(), checksum = checksum)
        assertEquals(false, uploader.safSource.published(record, wrong))
        assertEquals(null, db.backupTreeDao().file(file.id)!!.serverFileId)
        assertEquals(BackupFileStatus.CONFLICT, db.backupTreeDao().file(file.id)!!.status)
        assertEquals(SafUploadSource.PUBLICATION_CONFLICT, db.backupTreeDao().file(file.id)!!.failureReason)
        assertEquals(record, db.uploadSessionDao().get(record.clientRequestId))
        assertTrue(uploader.cleanupSaf())
        assertEquals(0, cancels.get())
    }

    @Test fun safFinalizingCancellationWaitsForReceiptWithoutSendingBytes() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        finalizing = true
        safTree.at("large.bin").lastModified = 2
        assertEquals(false, uploader.cleanupSaf())
        assertEquals(1, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).size)
        assertEquals(null, db.backupTreeDao().file(file.id)!!.serverFileId)
        finalizing = false
        completed = true
        assertTrue(uploader.cleanupSaf())
        assertEquals(101L, db.backupTreeDao().file(file.id)!!.serverFileId)
        assertTrue(patches.isEmpty())
    }

    @Test fun safOrphanReceiptStopsWithVisibleSourceErrorAndKeepsSession() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        val record = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        db.openHelper.writableDatabase.execSQL("DELETE FROM backup_files WHERE id = ${file.id}")
        completed = true
        assertTrue(uploader.cleanupSaf())
        assertEquals(SafUploadSource.PUBLICATION_CONFLICT, db.backupSourceDao().get(safSourceId)!!.registrationError)
        assertTrue(uploader.cleanupSaf())
        assertEquals(1, cancels.get())
        assertEquals(record.clientRequestId, db.uploadSessionDao().get(record.clientRequestId)!!.clientRequestId)
        assertTrue(db.backupTreeDao().files(safSourceId).isEmpty())
    }

    @Test fun safRepeatedReceiptForLinkedVersionRequiresCurrentSourceCheck() = runBlocking {
        val file = safFile()
        uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { true }
        db.backupTreeDao().updateFile(file.copy(serverFileId = 101, syncedChecksum = checksum, status = BackupFileStatus.SYNCED))
        completed = true
        safTree.at("large.bin").lastModified = 2
        assertTrue(uploader.cleanupSaf())
        assertEquals(BackupFileStatus.PENDING, db.backupTreeDao().file(file.id)!!.status)
        assertEquals(101L, db.backupTreeDao().file(file.id)!!.serverFileId)
        assertTrue(db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).isEmpty())
    }

    @Test fun safAddressChangeResumesSameSessionAtServerOffset() = runBlocking {
        val file = safFile()
        advanceClockAfterPatch = true
        assertEquals(ResumableResult.Progress, uploader.saf(file, "source-uuid", safUri(file), 7,
            WorkBudget(SyncClock { clockMs.get() }, 1)) { false })
        val record = db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).single()
        moveAddress()
        assertEquals(record.copy(serverUrl = account.serverUrl), db.uploadSessionDao().get(record.clientRequestId))
        assertTrue(uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { false } is ResumableResult.Complete)
        assertEquals(1, creates.get())
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertEquals(101L, db.backupTreeDao().file(file.id)!!.serverFileId)
    }

    @Test fun sessionStopDuringSafChunkKeepsSessionAndLoginRecoversUnacknowledgedOffset() = runBlocking {
        val file = safFile()
        val control = ru.tbcarus.photo_cloud_client.transfer.TransferControl()
        onPatch = { control.stop() }
        val job = launch(Dispatchers.IO) {
            control.run { uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { false } }
        }
        withTimeout(10000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt()), patches)
        assertEquals(1, db.uploadSessionDao().forAccount(account.serverUrl, account.accountId).size)
        control.resume()
        onPatch = {}
        assertTrue(control.run { uploader.saf(file, "source-uuid", safUri(file), 7, WorkBudget.UNLIMITED) { false } } is ResumableResult.Complete)
        assertEquals(listOf(SyncConfig.RESUMABLE_CHUNK_BYTES.toInt(), 3), patches)
        assertEquals(1, creates.get())
    }

    private suspend fun moveAddress() {
        val previous = account
        account = account.copy(serverUrl = "http://changed-address/")
        db.serverAddressDao().rebind(previous.serverUrl, account.serverUrl, account.accountId)
        `when`(accounts.current()).thenReturn(account)
        val network = wifi.current()!!
        val service = api.authUploadSessionService(previous.serverUrl, network)
        `when`(api.authUploadSessionService(account.serverUrl, network)).thenReturn(service)
        `when`(api.authUploadSessionService(account.serverUrl)).thenReturn(service)
    }

    private suspend fun safFile(): BackupFile {
        val context = ApplicationProvider.getApplicationContext<Application>()
        safTree = FakeTree(context, "Docs")
        safTree.file("large.bin", "x").also { it.bytes = bytes }
        safAccess = FakeAccess(context)
        safSourceId = db.backupSourceDao().insert(BackupSource(
            sourceUuid = "source-uuid", treeUri = safTree.treeUri.toString(), localName = "Docs", serverName = "Docs",
            serverRootFolderId = 7, serverUrl = account.serverUrl, accountId = account.accountId,
            registrationState = RegistrationState.ACTIVE, registrationError = null,
            accessState = SourceAccess.AVAILABLE, createdAt = 1
        ))
        val folderId = db.backupTreeDao().insertFolder(BackupFolder(
            sourceId = safSourceId, parentId = null, name = "Docs", relativePath = "", documentId = safTree.rootId,
            serverFolderId = 7, problem = null, seenGeneration = 1, listedGeneration = 1
        ))
        val file = BackupFile(sourceId = safSourceId, folderId = folderId, name = "large.bin", relativePath = "large.bin",
            documentId = safTree.at("large.bin").id, mimeType = "application/octet-stream", size = bytes.size.toLong(),
            lastModified = 1, checksum = checksum, serverFileId = null, syncedChecksum = null,
            status = BackupFileStatus.PENDING, failureReason = null, lastFailureAt = null, seenGeneration = 1, missingSince = null)
        val id = db.backupTreeDao().insertFile(file)
        uploader.safSource = SafUploadSource(db.backupSourceDao(), db.backupTreeDao(), safTree, safAccess, db)
        return file.copy(id = id)
    }

    private fun safUri(file: BackupFile) = safTree.documentUri(safTree.treeUri, file.documentId).toString()

    private fun file() = MediaFile(
        mediaStoreId = 42, uri = "content://media/42", displayName = "photo.jpg", relativePath = "DCIM/Camera/",
        mimeType = "image/jpeg", size = bytes.size.toLong(), createdAt = 1, lastModified = 2,
        checksum = checksum, status = MediaFileStatus.PENDING_UPLOAD
    )

    private fun respond(request: RecordedRequest): MockResponse {
        val path = request.path ?: ""
        return when {
            request.method == "POST" && path == "/api/v1/upload-sessions" -> {
                creates.incrementAndGet()
                val body = JSONObject(request.body.readUtf8())
                createIds += body.getString("clientRequestId")
                backupSources += body.optString("backupSource").takeUnless { it.isEmpty() }
                capturedDates += body.optString("capturedAt").takeUnless { it.isEmpty() }
                if (loseCreate) {
                    loseCreate = false
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                } else dto()
            }
            request.method == "GET" && path.endsWith(sessionId) -> {
                if (advanceClockAfterGet) clockMs.set(1)
                if (holdGet) {
                    getStarted.countDown()
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else dto()
            }
            request.method == "PATCH" && path.endsWith(sessionId) -> {
                if (challengePatch && request.getHeader("Authorization") == null) {
                    return MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Bearer")
                }
                assertEquals(offset.get().toString(), request.getHeader("Upload-Offset"))
                val length = request.body.size.toInt()
                receivedDigest?.let { digest ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (!request.body.exhausted()) {
                        val count = request.body.read(buffer)
                        digest.update(buffer, 0, count)
                    }
                }
                patches.add(length)
                offset.addAndGet(length.toLong())
                onPatch()
                if (advanceClockAfterPatch) clockMs.set(1)
                if (losePatch) {
                    losePatch = false
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                } else dto()
            }
            request.method == "POST" && path.endsWith("$sessionId/complete") -> {
                completes.incrementAndGet()
                completed = true
                if (loseComplete) {
                    loseComplete = false
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                } else dto()
            }
            request.method == "DELETE" && path.endsWith(sessionId) -> {
                cancels.incrementAndGet()
                MockResponse().setResponseCode(if (completed || finalizing) 409 else 200)
                    .setHeader("Content-Type", "application/json").setBody("{}")
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun dto(): MockResponse = MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
        .setBody("""{"id":"$sessionId","confirmedOffset":${offset.get()},"state":"${if (completed) "COMPLETED" else if (finalizing) "FINALIZING" else "UPLOADING"}","maxChunkSizeBytes":16777216,"result":${if (completed) """{"id":101,"folderId":7,"originalFilename":"large.bin","size":${bytes.size},"checksum":"$checksum"}""" else "null"}}""")
}
