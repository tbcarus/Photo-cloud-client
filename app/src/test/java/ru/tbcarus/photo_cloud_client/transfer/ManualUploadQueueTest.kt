package ru.tbcarus.photo_cloud_client.transfer

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.api.models.FilePageDto
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.media.ResumableUpload
import ru.tbcarus.photo_cloud_client.media.SyncConfig
import ru.tbcarus.photo_cloud_client.media.WorkBudget
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
class ManualUploadQueueTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val account = BackupAccount("http://server/", "alice")

    @Test fun largeFilesStartFifoAndCanCompleteOutOfOrderAcrossRoomReopen() = runBlocking {
        val name = "fifo-${UUID.randomUUID().toString().take(8)}.db"
        var db = AppDatabase.build(context, name)
        try {
            val checksum = "a".repeat(64)
            val size = SyncConfig.MULTIPART_MAX_BYTES + 1
            val calls = mutableListOf<String>()
            val docs = object : LocalDocuments(context) {
                override fun hasPersistedRead(uri: Uri) = true
                override fun describe(uri: Uri) = LocalFile(uri, uri.lastPathSegment, size, "video/mp4")
                override fun lastModified(uri: Uri): Long? = 1
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current() = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val resumable = Mockito.mock(ResumableUpload::class.java) { invocation ->
                when (invocation.method.name) {
                    "cleanupManual" -> true
                    "manual" -> {
                        val job = invocation.arguments[0] as ManualUploadJob
                        calls += job.id
                        runBlocking {
                            db.uploadSessionDao().insert(ru.tbcarus.photo_cloud_client.media.UploadSessionRecord(
                                job.sessionRequestId!!, job.serverUrl, job.accountId, "MANUAL", job.id, job.uri,
                                job.folderId, job.name, job.size!!, job.lastModified!!, false, checksum, nextPollAt = 15_000))
                        }
                        ru.tbcarus.photo_cloud_client.media.ResumableResult.Waiting(15_000)
                    }
                    else -> org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation)
                }
            }
            val remote = object : TransferRemote(Mockito.mock(ApiServiceFactory::class.java)) {
                override suspend fun children(folderId: Long): RemoteResult<List<FolderDto>> = RemoteResult.Success(emptyList())
                override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> = RemoteResult.Success(FilePageDto())
            }
            fun queue() = ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote, resumable, Mockito.mock(ManualUploadScheduler::class.java))
            val jobs = (1..2).map { n -> ManualUploadJob("job$n", account.serverUrl, account.accountId,
                "content://test/$n.mp4", "$n.mp4", size, "video/mp4", 1, 7, false, checksum = checksum,
                createdAt = n.toLong(), operationId = "pair") }
            db.manualUploadDao().insert(jobs)
            assertEquals(ManualQueueRun.Done, queue().runDetailed(WorkBudget.UNLIMITED))
            assertEquals(listOf("job1", "job2"), calls)
            val requestId = db.manualUploadDao().get("job1")!!.sessionRequestId
            db.close()
            db = AppDatabase.build(context, name)
            assertEquals(requestId, db.manualUploadDao().get("job1")!!.sessionRequestId)
            assertEquals(ManualUploadJob.RUNNING, db.manualUploadDao().get("job2")!!.status)
            assertEquals(2, db.uploadSessionDao().countActivePublications())
            val secondId = db.manualUploadDao().get("job2")!!.sessionRequestId!!
            assertTrue(db.manualUploadDao().finishSession("job2", secondId, true))
            assertEquals(ManualUploadJob.RUNNING, db.manualUploadDao().get("job1")!!.status)
            assertEquals(ManualQueueRun.Done, queue().runDetailed(WorkBudget.UNLIMITED))
            assertEquals(listOf("job1", "job2"), calls)
            assertTrue(db.manualUploadDao().finishSession("job1", requestId!!, true))
            assertTrue(jobs.all { db.manualUploadDao().get(it.id)!!.status == ManualUploadJob.COMPLETED })
            assertTrue(jobs.all { db.manualUploadDao().get(it.id)!!.confirmedOffset == size })
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun cancellationNetworkFailureAfterProgressStillRequiresBackoff() = runBlocking {
        val name = "cancel-${UUID.randomUUID().toString().take(8)}.db"
        val db = AppDatabase.build(context, name)
        try {
            val job = ManualUploadJob("job", account.serverUrl, account.accountId,
                "content://test/large.mp4", "large.mp4", SyncConfig.MULTIPART_MAX_BYTES + 1,
                "video/mp4", 1, 7, false, checksum = "a".repeat(64),
                status = ManualUploadJob.RUNNING, sessionRequestId = "request", operationId = "op")
            db.manualUploadDao().insert(listOf(job))
            val docs = object : LocalDocuments(context) {
                override fun hasPersistedRead(uri: Uri) = true
                override fun describe(uri: Uri) = LocalFile(uri, job.name, job.size, job.mimeType)
                override fun lastModified(uri: Uri): Long? = 1
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current() = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            var cancels = 0
            val resumable = Mockito.mock(ResumableUpload::class.java) { invocation ->
                when (invocation.method.name) {
                    "cleanupManual" -> true
                    "manual" -> {
                        runBlocking { db.manualUploadDao().requestCancel(job.id) }
                        ru.tbcarus.photo_cloud_client.media.ResumableResult.Progress
                    }
                    "cancelManual" -> { cancels++; ru.tbcarus.photo_cloud_client.media.ResumableResult.Retry }
                    else -> org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation)
                }
            }
            val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs,
                Mockito.mock(TransferRemote::class.java), resumable, Mockito.mock(ManualUploadScheduler::class.java))
            assertEquals(ManualQueueRun.Retry, queue.runDetailed(WorkBudget.UNLIMITED))
            assertEquals(1, cancels)
            assertEquals(ManualUploadJob.CANCEL_PENDING, db.manualUploadDao().get(job.id)!!.status)
            assertEquals("request", db.manualUploadDao().get(job.id)!!.sessionRequestId)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun batchesOf20And41FinishWithoutErrorRetries() = runBlocking {
        for (count in listOf(20, 41)) {
            val name = "batch-${UUID.randomUUID().toString().take(8)}.db"
            val db = AppDatabase.build(context, name)
            try {
                val sent = mutableListOf<String>()
                val checksum = "a".repeat(64)
                val docs = object : LocalDocuments(context) {
                    override fun hasPersistedRead(uri: Uri) = true
                    override fun describe(uri: Uri) = LocalFile(uri, uri.lastPathSegment, 3, "image/jpeg")
                    override fun lastModified(uri: Uri): Long? = 1
                    override fun open(uri: Uri): InputStream = ByteArrayInputStream(byteArrayOf(1, 2, 3))
                }
                val remote = object : TransferRemote(Mockito.mock(ApiServiceFactory::class.java)) {
                    override suspend fun children(folderId: Long): RemoteResult<List<FolderDto>> = RemoteResult.Success(emptyList())
                    override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> = RemoteResult.Success(FilePageDto())
                    override suspend fun upload(folderId: Long, name: String, body: RequestBody): RemoteResult<FileItemDto> {
                        sent += name
                        return RemoteResult.Success(FileItemDto(id = sent.size.toLong(), checksum = checksum))
                    }
                }
                val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                    override suspend fun current() = account
                    override fun observe(): Flow<BackupAccount?> = flowOf(account)
                }
                val resumable = Mockito.mock(ResumableUpload::class.java)
                Mockito.`when`(resumable.cleanupManual(account, WorkBudget.UNLIMITED)).thenReturn(true)
                val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote, resumable, Mockito.mock(ManualUploadScheduler::class.java))
                val jobs = (1..count).map { n -> ManualUploadJob("job$n", account.serverUrl, account.accountId,
                    "content://test/$n.jpg", "$n.jpg", 3, "image/jpeg", 1, 7, false, checksum = checksum,
                    createdAt = n.toLong(), operationId = "batch") }
                db.manualUploadDao().insert(jobs)
                val exhausted = WorkBudget(ru.tbcarus.photo_cloud_client.media.SyncClock { 0 }, 0)
                Mockito.`when`(resumable.cleanupManual(account, exhausted)).thenReturn(true)
                assertEquals(ManualQueueRun.Continue(), queue.runDetailed(exhausted))
                assertTrue(sent.isEmpty())
                assertEquals(if (count == 20) ManualQueueRun.Done else ManualQueueRun.Continue(), queue.runDetailed(WorkBudget.UNLIMITED))
                assertEquals(20, sent.size)
                if (count == 41) {
                    assertEquals(ManualQueueRun.Continue(), queue.runDetailed(WorkBudget.UNLIMITED))
                    assertEquals(40, sent.size)
                    assertEquals(ManualQueueRun.Done, queue.runDetailed(WorkBudget.UNLIMITED))
                }
                assertEquals(jobs.map { it.name }, sent)
                assertTrue(jobs.all { db.manualUploadDao().get(it.id)!!.status == ManualUploadJob.COMPLETED })
                assertEquals(ManualQueueRun.Done, queue.runDetailed(WorkBudget.UNLIMITED))
                assertEquals(count, sent.size)
            } finally { db.close(); context.deleteDatabase(name) }
        }
    }

    @Test fun mediaStoreJobSurvivesReopeningDatabaseAndReportsRevokedAccess() = runBlocking {
        val name = "manual-media-${UUID.randomUUID().toString().take(8)}.db"
        var db = AppDatabase.build(context, name)
        try {
            var readable = true
            val docs = object : LocalDocuments(context) {
                override fun hasBackgroundRead(uri: Uri) = readable
                override fun hasPersistedRead(uri: Uri): Boolean = error("MediaStore must not use SAF grants")
                override fun describe(uri: Uri) = LocalFile(uri, "local.mp4", 3, "video/mp4")
                override fun lastModified(uri: Uri): Long? = 1
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current() = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val resumable = Mockito.mock(ResumableUpload::class.java)
            Mockito.`when`(resumable.cleanupManual(account, WorkBudget.UNLIMITED)).thenReturn(true)
            fun queue() = ManualUploadQueue(db.manualUploadDao(), accounts, docs, Mockito.mock(TransferRemote::class.java), resumable, Mockito.mock(ManualUploadScheduler::class.java))
            queue().enqueue(UploadDestination(7, false), listOf(Uri.parse("content://media/external/video/media/7")), account)
            val job = db.manualUploadDao().next(account.serverUrl, account.accountId)!!
            assertEquals(ManualUploadJob.QUEUED, job.status)
            db.close()
            db = AppDatabase.build(context, name)
            readable = false
            assertFalse(queue().run(WorkBudget.UNLIMITED))
            val failed = db.manualUploadDao().get(job.id)!!
            assertEquals(ManualUploadJob.FAILED, failed.status)
            assertTrue(!failed.error.isNullOrBlank())
            assertEquals(job.uri, failed.uri)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun filesAreSentInRoomOrderAndOnlyOnce() = runBlocking {
        val name = "manual-queue-${UUID.randomUUID().toString().take(8)}.db"
        val db = AppDatabase.build(context, name)
        try {
            val data = mapOf("content://test/1" to "one", "content://test/2" to "two")
            val docs = object : LocalDocuments(context) {
                override fun hasPersistedRead(uri: Uri) = true
                override fun describe(uri: Uri) = LocalFile(uri, if (uri.toString().endsWith("1")) "one.jpg" else "two.jpg", 3, "image/jpeg")
                override fun lastModified(uri: Uri): Long? = 1
                override fun open(uri: Uri): InputStream = ByteArrayInputStream(data.getValue(uri.toString()).toByteArray())
            }
            val sent = ArrayList<String>()
            val remote = object : TransferRemote(Mockito.mock(ApiServiceFactory::class.java)) {
                override suspend fun children(folderId: Long): RemoteResult<List<FolderDto>> = RemoteResult.Success(emptyList())
                override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> = RemoteResult.Success(FilePageDto())
                override suspend fun upload(folderId: Long, name: String, body: RequestBody): RemoteResult<FileItemDto> {
                    sent += name
                    val bytes = if (name == "one.jpg") "one" else "two"
                    val checksum = java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                    return RemoteResult.Success(FileItemDto(id = sent.size.toLong(), checksum = checksum))
                }
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current(): BackupAccount = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val resumable = Mockito.mock(ResumableUpload::class.java)
            Mockito.`when`(resumable.cleanupManual(account, WorkBudget.UNLIMITED)).thenReturn(true)
            val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote, resumable,
                Mockito.mock(ManualUploadScheduler::class.java))
            val jobs = data.keys.mapIndexed { index, uri ->
                ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId, uri,
                    if (index == 0) "one.jpg" else "two.jpg", 3, "image/jpeg", 1, 7, false,
                    createdAt = index.toLong(), operationId = java.util.UUID.randomUUID().toString())
            }
            db.manualUploadDao().insert(jobs)
            assertFalse(queue.run(WorkBudget.UNLIMITED))
            assertEquals(listOf("one.jpg", "two.jpg"), sent)
            assertTrue(jobs.all { db.manualUploadDao().get(it.id)?.status == ManualUploadJob.COMPLETED })
            assertFalse(queue.run(WorkBudget.UNLIMITED))
            assertEquals(2, sent.size)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun sessionStopPreservesLibraryJobsAndResumeDoesNotResendPublishedFile() = runBlocking {
        val dbName = "manual-logout-${UUID.randomUUID().toString().take(8)}.db"
        val db = AppDatabase.build(context, dbName)
        try {
            val control = TransferControl()
            val checksum = "a".repeat(64)
            val published = mutableListOf<FileItemDto>()
            val sent = mutableListOf<String>()
            var stop = true
            val docs = object : LocalDocuments(context) {
                override fun hasPersistedRead(uri: Uri) = true
                override fun describe(uri: Uri) = LocalFile(uri, uri.lastPathSegment, 3, "image/jpeg")
                override fun lastModified(uri: Uri): Long? = 1
                override fun open(uri: Uri): InputStream = ByteArrayInputStream("abc".toByteArray())
            }
            val remote = object : TransferRemote(Mockito.mock(ApiServiceFactory::class.java)) {
                override suspend fun children(folderId: Long): RemoteResult<List<FolderDto>> = RemoteResult.Success(emptyList())
                override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> =
                    RemoteResult.Success(FilePageDto(items = published.toList()))
                override suspend fun upload(folderId: Long, name: String, body: RequestBody): RemoteResult<FileItemDto> {
                    sent += name
                    val receipt = FileItemDto(id = sent.size.toLong(), originalFilename = name, size = 3, checksum = checksum)
                    published += receipt
                    if (stop) control.stop()
                    return RemoteResult.Success(receipt)
                }
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current(): BackupAccount = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val resumable = Mockito.mock(ResumableUpload::class.java)
            Mockito.`when`(resumable.cleanupManual(account, WorkBudget.UNLIMITED)).thenReturn(true)
            val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote, resumable,
                Mockito.mock(ManualUploadScheduler::class.java))
            val jobs = (1..2).map { n -> ManualUploadJob("job$n", account.serverUrl, account.accountId,
                "content://test/$n.jpg", "$n.jpg", 3, "image/jpeg", 1, 7, false, checksum = checksum, createdAt = n.toLong(), operationId = java.util.UUID.randomUUID().toString()) }
            db.manualUploadDao().insert(jobs)
            try { control.run { queue.run(WorkBudget.UNLIMITED) }; org.junit.Assert.fail() }
            catch (_: TransferControl.Stopped) { }
            assertEquals(listOf("1.jpg"), sent)
            assertTrue(jobs.all { db.manualUploadDao().get(it.id)?.status != ManualUploadJob.FAILED })
            control.resume()
            stop = false
            assertFalse(control.run { queue.run(WorkBudget.UNLIMITED) })
            assertEquals(listOf("1.jpg", "2.jpg"), sent)
            assertTrue(jobs.all { db.manualUploadDao().get(it.id)?.status == ManualUploadJob.COMPLETED })
        } finally { db.close(); context.deleteDatabase(dbName) }
    }

    @Test fun unknownAndTooLargeFilesFailWithoutOpeningSource() = runBlocking {
        val name = "manual-sizes-${UUID.randomUUID().toString().take(8)}.db"
        val db = AppDatabase.build(context, name)
        try {
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current(): BackupAccount = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val resumable = Mockito.mock(ResumableUpload::class.java)
            Mockito.`when`(resumable.cleanupManual(account, WorkBudget.UNLIMITED)).thenReturn(true)
            val queue = ManualUploadQueue(db.manualUploadDao(), accounts, Mockito.mock(LocalDocuments::class.java),
                Mockito.mock(TransferRemote::class.java), resumable, Mockito.mock(ManualUploadScheduler::class.java))
            val jobs = listOf(null, SyncConfig.RESUMABLE_MAX_BYTES + 1).mapIndexed { index, size ->
                ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
                    "content://test/$index", "file$index", size, null, null, 7, false, createdAt = index.toLong(), operationId = java.util.UUID.randomUUID().toString())
            }
            db.manualUploadDao().insert(jobs)
            assertFalse(queue.run(WorkBudget.UNLIMITED))
            assertTrue(jobs.all { db.manualUploadDao().get(it.id)?.status == ManualUploadJob.FAILED })
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun lostMultipartResponseIsReconciledByFolderNameWithoutSecondPost() = runBlocking {
        val name = "manual-uncertain-${UUID.randomUUID().toString().take(8)}.db"
        val db = AppDatabase.build(context, name)
        try {
            val uri = Uri.parse("content://test/lost")
            val bytes = "small".toByteArray()
            val checksum = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val docs = object : LocalDocuments(context) {
                override fun hasPersistedRead(uri: Uri) = true
                override fun describe(uri: Uri) = LocalFile(uri, "small.jpg", bytes.size.toLong(), "image/jpeg")
                override fun open(uri: Uri): InputStream = ByteArrayInputStream(bytes)
            }
            var posts = 0
            var published = false
            val remote = object : TransferRemote(Mockito.mock(ApiServiceFactory::class.java)) {
                override suspend fun children(folderId: Long): RemoteResult<List<FolderDto>> = RemoteResult.Success(emptyList())
                override suspend fun files(folderId: Long, page: Int): RemoteResult<FilePageDto> =
                    RemoteResult.Success(FilePageDto(items = if (published) listOf(FileItemDto(9, originalFilename = "small.jpg",
                        size = bytes.size.toLong(), checksum = checksum)) else emptyList()))
                override suspend fun upload(folderId: Long, name: String, body: RequestBody): RemoteResult<FileItemDto> {
                    posts++
                    published = true
                    return RemoteResult.NetworkError(IOException("Ответ потерян"))
                }
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current(): BackupAccount = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val resumable = Mockito.mock(ResumableUpload::class.java)
            Mockito.`when`(resumable.cleanupManual(account, WorkBudget.UNLIMITED)).thenReturn(true)
            val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote, resumable,
                Mockito.mock(ManualUploadScheduler::class.java))
            val job = ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
                uri.toString(), "small.jpg", bytes.size.toLong(), "image/jpeg", null, 7, false, operationId = java.util.UUID.randomUUID().toString())
            db.manualUploadDao().insert(listOf(job))
            assertEquals(ManualQueueRun.Retry, queue.runDetailed(WorkBudget.UNLIMITED))
            assertEquals(ManualUploadJob.UNCERTAIN, db.manualUploadDao().get(job.id)?.status)
            assertFalse(queue.run(WorkBudget.UNLIMITED))
            assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get(job.id)?.status)
            assertEquals(1, posts)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun persistedUriIsReleasedOnlyAfterLastTerminalJobIsDismissed() = runBlocking {
        val name = "manual-release-${UUID.randomUUID().toString().take(8)}.db"
        val db = AppDatabase.build(context, name)
        try {
            val uri = Uri.parse("content://test/shared")
            var released = 0
            val docs = object : LocalDocuments(context) {
                override fun releaseRead(uri: Uri) { released++ }
            }
            val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
                override suspend fun current(): BackupAccount = account
                override fun observe(): Flow<BackupAccount?> = flowOf(account)
            }
            val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs,
                Mockito.mock(TransferRemote::class.java), Mockito.mock(ResumableUpload::class.java),
                Mockito.mock(ManualUploadScheduler::class.java))
            val jobs = (1..2).map {
                ManualUploadJob(UUID.randomUUID().toString(), account.serverUrl, account.accountId,
                    uri.toString(), "file$it", 5, null, null, 7, false, status = ManualUploadJob.COMPLETED, operationId = java.util.UUID.randomUUID().toString())
            }
            db.manualUploadDao().insert(jobs)
            queue.dismiss(jobs[0].id)
            assertEquals(0, released)
            queue.dismiss(jobs[1].id)
            assertEquals(1, released)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
