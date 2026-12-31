package ru.tbcarus.photo_cloud_client.transfer

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.api.models.*
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.*
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
// Нативный SQLite проверяет переоткрытие файловой БД с WAL.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FolderUploadPreparationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val owner = BackupAccount("http://server/", "alice")
    private val tree = Uri.parse("content://documents/tree/root")
    private fun dir(id: String) = DocumentRow(id, id, DocumentsContract.Document.MIME_TYPE_DIR, null, 0)
    private fun file(id: String, size: Long = 3) = DocumentRow(id, "$id.jpg", "image/jpeg", size, 0, 1)

    private inner class Fixture : AutoCloseable {
        // Robolectric включает имя теста в путь: короткое имя оставляет место для файлов WAL на Windows.
        val name = "f-${UUID.randomUUID().toString().take(8)}.db"
        var db = AppDatabase.build(context, name)
        val account = MutableStateFlow<BackupAccount?>(owner)
        val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
            override suspend fun current() = account.value
            override fun observe(): Flow<BackupAccount?> = account
        }
        val treeRows = mutableMapOf("root" to emptyList<DocumentRow>())
        var readable = true
        var scans = 0
        var now = 0L // Управляемые миллисекунды бюджета.
        var describeCost = 0L
        var scanCost = 0L
        var beforeDescribe: ((String) -> Unit)? = null
        var allowBytes = false
        val docs = object : LocalDocuments(context) {
            override fun persistRead(uri: Uri) { check(readable) }
            override fun hasBackgroundRead(uri: Uri) = readable
            override fun treeName(treeUri: Uri) = "Trip"
            override fun children(treeUri: Uri, parentId: String): List<DocumentRow>? {
                scans++; now += scanCost; return treeRows[parentId]
            }
            override fun describe(uri: Uri): LocalFile {
                now += describeCost
                val id = DocumentsContract.getDocumentId(uri)
                beforeDescribe?.invoke(id)
                val row = treeRows.values.flatten().first { it.id == id }
                return LocalFile(uri, row.name, row.size, row.mimeType)
            }
            override fun lastModified(uri: Uri): Long? = treeRows.values.flatten()
                .firstOrNull { it.id == DocumentsContract.getDocumentId(uri) }?.lastModified
            override fun open(uri: Uri): java.io.InputStream {
                check(allowBytes) { "Preparation must not read bytes" }
                return "abc".byteInputStream()
            }
        }
        val cloud = mutableListOf(FolderDto(1, null, "Root", "ROOT"))
        var cloudFiles = emptyList<FileItemDto>()
        var creates = 0
        var lostResponse = false
        var blocked: RemoteResult.HttpError? = null
        var beforeCreate: (suspend () -> Unit)? = null
        var createConflict = false
        var filePages: ((Long, Int) -> FilePageDto)? = null
        var beforeUpload: (suspend () -> Unit)? = null
        var afterUpload: (suspend () -> Unit)? = null
        val uploaded = mutableListOf<String>()
        val remote = object : TransferRemote(Mockito.mock(ApiServiceFactory::class.java)) {
            override suspend fun root() = RemoteResult.Success(cloud.first())
            override suspend fun children(folderId: Long): RemoteResult<List<FolderDto>> =
                blocked ?: RemoteResult.Success(cloud.filter { it.parentId == folderId })
            override suspend fun files(folderId: Long, page: Int) = RemoteResult.Success(
                filePages?.invoke(folderId, page) ?: FilePageDto(items = cloudFiles))
            override suspend fun createFolder(parentId: Long, name: String): RemoteResult<FolderDto> {
                beforeCreate?.invoke()
                if (createConflict) return RemoteResult.HttpError(409, "Conflict")
                creates++
                val folder = FolderDto(cloud.size.toLong() + 1, parentId, name, "USER")
                cloud += folder
                if (lostResponse) { lostResponse = false; return RemoteResult.NetworkError(IOException("lost")) }
                return RemoteResult.Success(folder)
            }
            override suspend fun upload(folderId: Long, name: String, body: okhttp3.RequestBody): RemoteResult<FileItemDto> {
                beforeUpload?.invoke()
                val sink = okio.Buffer()
                body.writeTo(sink)
                uploaded += name
                afterUpload?.invoke()
                return RemoteResult.Success(FileItemDto(id = 100, originalFilename = name, size = 3,
                    checksum = sink.readByteString().sha256().hex()))
            }
        }
        val scheduler = Mockito.mock(ManualUploadScheduler::class.java)
        val control = TransferControl()
        fun queue() = ManualUploadQueue(db.manualUploadDao(), accounts, docs, remote,
            Mockito.mock(ResumableUpload::class.java) { call ->
                if (call.method.name == "cleanupManual") true else org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
            }, scheduler, db.folderUploadDao()).apply { admission = UploadAdmission(db.uploadSessionDao()) }
        fun preparer(remoteOverride: TransferRemote = remote) = FolderUploadPreparer(db.folderUploadDao(), accounts, docs,
            remoteOverride, queue(), scheduler, control)
        suspend fun enqueue(p: FolderUploadPreparer = preparer()) = p.enqueue(UploadDestination(1, true, "Root", listOf(1)), tree)
        suspend fun row(id: String) = db.folderUploadDao().get(id)!!
        suspend fun jobs(id: String) = db.manualUploadDao().operation(owner.serverUrl, owner.accountId, id)
        suspend fun workerTurn() {
            // Штатные 420 секунд Worker соответствуют 35 мс управляемого времени фикстуры.
            val clock = SyncClock { now * (SyncConfig.WORKER_TIME_BUDGET_MS / 35) }
            val factory = object : androidx.work.WorkerFactory() {
                override fun createWorker(c: android.content.Context, name: String, params: androidx.work.WorkerParameters) =
                    ManualUploadWorker(c, params, queue(), clock, preparer())
            }
            val worker = androidx.work.testing.TestListenableWorkerBuilder<ManualUploadWorker>(context)
                .setWorkerFactory(factory).build()
            assertEquals(androidx.work.ListenableWorker.Result.success(), worker.doWork())
        }
        fun reopen() { db.close(); db = AppDatabase.build(context, name) }
        override fun close() { db.close(); context.deleteDatabase(name) }
    }

    @Test fun wideDirectoryResumesPerFileAcrossRoomReopensAndChangedOrder() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = (1..11).map { file("f$it") }
            f.describeCost = 10
            val id = f.enqueue()
            val progress = mutableListOf<Int>()
            repeat(3) {
                f.workerTurn()
                progress += if (f.row(id).state == FolderUploadPreparation.COMPLETED) f.jobs(id).size
                    else f.db.folderUploadDao().entries(id).count { !it.isDirectory && it.prepared }
                if (it < 2) assertTrue(f.jobs(id).isEmpty())
                f.treeRows["root"] = f.treeRows.getValue("root").reversed()
                f.reopen()
            }
            assertEquals(listOf(4, 8, 11), progress)
            assertEquals(1, f.scans)
            assertEquals(110L, f.now) // Полная подготовка заведомо дольше 35 мс.
            assertEquals((1..11).map { "f$it.jpg" }.toSet(), f.jobs(id).map { it.relativePath }.toSet())
            assertEquals(11, f.jobs(id).map { it.uri }.distinct().size)
            assertTrue(f.db.folderUploadDao().entries(id).isEmpty())
            println("P051 wide runs=3 progress=$progress budget=35ms total=${f.now}ms")
        }
    }

    @Test fun deepTreeAndEmptyFoldersResumeWithoutRepeatingCompletedDirectories() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(dir("d1"))
            for (depth in 1..8) f.treeRows["d$depth"] =
                if (depth == 8) emptyList() else listOf(dir("d${depth + 1}"))
            f.scanCost = 10
            val id = f.enqueue()
            val progress = mutableListOf<Int>()
            repeat(3) {
                f.workerTurn()
                progress += f.scans
                f.reopen()
            }
            assertEquals(listOf(4, 8, 9), progress)
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
            assertEquals(9, f.creates)
            for (depth in 1..8) assertEquals(if (depth == 1) "Trip" else "d${depth - 1}",
                f.cloud.single { it.id == f.cloud.single { it.name == "d$depth" }.parentId }.name)
            println("P051 deep runs=3 progress=$progress budget=35ms total=${f.now}ms")
        }
    }

    @Test fun readyFilePrecedesLongPreparationAcrossThreeWorkerRuns() = runBlocking {
        Fixture().use { f ->
            f.allowBytes = true
            f.treeRows["root"] = (1..10).map { file("f$it") }
            f.treeRows["standalone"] = listOf(file("ready"))
            f.queue().enqueue(UploadDestination(1, true, "Root", listOf(1)), listOf(f.docs.documentUri(tree, "ready")))
            val id = f.enqueue()
            val firstUpload = CompletableDeferred<Unit>()
            val createStarted = CompletableDeferred<Unit>()
            f.beforeCreate = { createStarted.complete(Unit); withTimeout(5_000) { firstUpload.await() } }
            f.beforeUpload = { withTimeout(5_000) { createStarted.await() } }
            f.afterUpload = {
                assertEquals(FolderUploadPreparation.PREPARING, f.row(id).state)
                assertTrue(f.jobs(id).isEmpty())
                firstUpload.complete(Unit)
            }
            f.describeCost = 10
            val progress = mutableListOf<Int>()
            repeat(3) {
                f.workerTurn()
                progress += if (f.row(id).state == FolderUploadPreparation.COMPLETED) f.jobs(id).size
                    else f.db.folderUploadDao().entries(id).count { !it.isDirectory && it.prepared }
                f.reopen()
            }
            assertEquals(listOf(3, 7, 10), progress)
            assertEquals(listOf("ready.jpg"), f.uploaded)
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertEquals(10, f.jobs(id).map { it.uri }.distinct().size)
            println("P051 ready+wide Worker runs=3 progress=$progress ready uploaded in run=1 before first folder checkpoint")
        }
    }

    @Test fun fileInsideMaximumDepthFolderRemainsAllowed() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(dir("d1"))
            for (depth in 1..MAX_TREE_DEPTH) f.treeRows["d$depth"] =
                if (depth == MAX_TREE_DEPTH) listOf(file("leaf")) else listOf(dir("d${depth + 1}"))
            val id = f.enqueue()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertEquals(1, f.jobs(id).size)
            assertEquals(MAX_TREE_DEPTH + 2, f.jobs(id).single().destinationPath.size)
        }
    }

    @Test fun readyFileUploadsWhilePreparationWaitsAndBusyQueueDoesNotStarvePreparation() = runBlocking {
        Fixture().use { f ->
            f.allowBytes = true
            f.treeRows["root"] = listOf(file("folder"))
            f.treeRows["standalone"] = (1..21).map { file("ready$it") }
            val queue = f.queue()
            val p = f.preparer()
            val id = f.enqueue(p)
            queue.enqueue(UploadDestination(1, true, "Root", listOf(1)),
                f.treeRows.getValue("standalone").map { f.docs.documentUri(tree, it.id) })
            val createStarted = CompletableDeferred<Unit>()
            val firstUploaded = CompletableDeferred<Unit>()
            val preparationAdvanced = CompletableDeferred<Unit>()
            f.beforeCreate = { createStarted.complete(Unit); withTimeout(5_000) { firstUploaded.await() } }
            f.beforeDescribe = { if (it == "folder") preparationAdvanced.complete(Unit) }
            f.beforeUpload = {
                if (f.uploaded.isEmpty()) {
                    withTimeout(5_000) { createStarted.await() }
                    assertEquals(FolderUploadPreparation.PREPARING, f.row(id).state)
                    assertTrue(f.jobs(id).isEmpty())
                } else withTimeout(5_000) { preparationAdvanced.await() }
            }
            f.afterUpload = { if (f.uploaded.size == 1) firstUploaded.complete(Unit) }
            val factory = object : androidx.work.WorkerFactory() {
                override fun createWorker(c: android.content.Context, name: String, params: androidx.work.WorkerParameters) =
                    ManualUploadWorker(c, params, queue, SyncClock { f.now }, p)
            }
            val worker = androidx.work.testing.TestListenableWorkerBuilder<ManualUploadWorker>(context)
                .setWorkerFactory(factory).build()
            assertEquals(androidx.work.ListenableWorker.Result.success(), withTimeout(10_000) { worker.doWork() })
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertTrue(f.uploaded.contains("ready1.jpg"))
            assertEquals(20, f.uploaded.size)
            assertTrue(queue.hasRunnableFiles())
            assertTrue(f.db.manualUploadDao().observeAll().first().any { it.name == "ready21.jpg" && it.status == ManualUploadJob.QUEUED })
            println("P051 Worker: ready1 uploaded at PREPARING; folder prepared while 21 ready files remain runnable")
        }
    }

    @Test fun cancellationAndRevokedAccessAtCheckpointDoNotResurrectOrAffectOtherOperation() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = (1..5).map { file("f$it") }
            f.describeCost = 10
            val first = f.enqueue()
            val second = f.enqueue()
            f.preparer().run(WorkBudget(SyncClock { f.now }, 15))
            assertEquals(2, f.db.folderUploadDao().entries(first).count { !it.isDirectory && it.prepared })
            f.reopen()
            f.preparer().cancel(first)
            f.reopen()
            assertTrue(f.db.folderUploadDao().entries(first).isEmpty())
            f.readable = false
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(second).state)
            f.readable = true
            f.preparer().retry(second)
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.CANCELLED, f.row(first).state)
            assertTrue(f.jobs(first).isEmpty())
            assertEquals(5, f.jobs(second).size)
            assertEquals(1, f.creates)
            f.preparer().cancel(second)
            f.reopen()
            assertTrue(f.jobs(second).all { it.status == ManualUploadJob.CANCELLED })
            assertEquals(2, f.cloud.size) // Переиспользованная папка не удаляется.
        }
    }

    @Test fun sourceVersionChangeAfterCheckpointFailsAndExplicitRetryRebuildsSnapshot() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(file("one"), file("two"))
            f.describeCost = 10
            val id = f.enqueue()
            f.preparer().run(WorkBudget(SyncClock { f.now }, 5))
            f.reopen()
            f.treeRows["root"] = listOf(file("one"), file("two").copy(lastModified = 2))
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
            f.preparer().retry(id)
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(2L, f.jobs(id).single { it.name == "two.jpg" }.lastModified)
        }
    }

    @Test fun restartAtHandoffBoundaryAndCancellationKeepTheWholeSetAtomic() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(file("one"))
            f.describeCost = 10
            val id = f.enqueue()
            f.preparer().run(WorkBudget(SyncClock { f.now }, 10))
            f.reopen()
            assertTrue(f.db.folderUploadDao().entries(id).all { it.prepared })
            assertTrue(f.jobs(id).isEmpty())
            assertEquals(0, transferOperations(f.jobs(id), listOf(f.row(id)), TransferState.Idle, owner).single().saved)
            f.preparer().run(WorkBudget.UNLIMITED)
            f.reopen()
            assertEquals(1, f.jobs(id).size)
            assertTrue(f.db.folderUploadDao().entries(id).isEmpty())
            f.preparer().cancel(id)
            f.reopen()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(ManualUploadJob.CANCELLED, f.jobs(id).single().status)

            val cancelled = f.enqueue()
            f.preparer().run(WorkBudget(SyncClock { f.now }, 10))
            f.reopen()
            assertTrue(f.db.folderUploadDao().entries(cancelled).all { it.prepared })
            f.preparer().cancel(cancelled)
            f.reopen()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertTrue(f.jobs(cancelled).isEmpty())
            assertTrue(f.db.folderUploadDao().entries(cancelled).isEmpty())
            assertEquals(FolderUploadPreparation.CANCELLED, f.row(cancelled).state)
        }
    }

    @Test fun equalFolderNamesMergeOnlyWithinTheirParentAndExistingDataSurvivesCancel() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(dir("a"), dir("b"), dir("a2").copy(name = "a"))
            f.treeRows["a"] = listOf(dir("nestedA").copy(name = "same"))
            f.treeRows["b"] = listOf(dir("nestedB").copy(name = "same"))
            f.treeRows["a2"] = listOf(file("another"))
            f.treeRows["nestedA"] = listOf(file("one"))
            f.treeRows["nestedB"] = listOf(file("two"))
            f.cloud += FolderDto(2, 1, "Trip", "USER")
            f.cloud += FolderDto(3, 2, "a", "USER")
            f.cloudFiles = listOf(FileItemDto(id = 9, originalFilename = "foreign.jpg", checksum = "foreign", size = 17))
            val id = f.enqueue()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertEquals(3, f.jobs(id).size)
            assertEquals(1, f.cloud.count { it.name == "a" })
            assertEquals(2, f.cloud.count { it.name == "same" })
            assertEquals(2, f.cloud.filter { it.name == "same" }.map { it.parentId }.distinct().size)
            val cloudBefore = f.cloud.toList()
            f.preparer().cancel(id)
            assertEquals(cloudBefore, f.cloud)
            assertEquals("foreign", f.cloudFiles.single().checksum)
        }
    }

    @Test fun conflictRechecksAllFilePagesOfTheSameParent() = runBlocking {
        Fixture().use { f ->
            val pages = mutableListOf<Pair<Long, Int>>()
            var conflict = false
            f.filePages = { parent, page ->
                pages += parent to page
                FilePageDto(items = if (conflict && page == 1) listOf(FileItemDto(id = 9, originalFilename = "Trip"))
                    else emptyList(), hasNext = page == 0)
            }
            f.beforeCreate = { conflict = true }
            f.createConflict = true
            val id = f.enqueue()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(TransferManager.NAME_TAKEN_BY_FILE, f.row(id).error)
            assertEquals(listOf(1L to 0, 1L to 1, 1L to 0, 1L to 1), pages)
            assertTrue(f.jobs(id).isEmpty())
            assertEquals(0, f.creates)
        }
    }

    @Test fun resumedCheckpointRevalidatesManagedDestinationAndSourceAccess() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = (1..3).map { file("f$it") }
            f.describeCost = 10
            val id = f.enqueue()
            f.preparer().run(WorkBudget(SyncClock { f.now }, 10))
            f.reopen()
            f.readable = false
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
            assertEquals(1, f.db.folderUploadDao().entries(id).count { !it.isDirectory && it.prepared })
            f.readable = true
            f.preparer().retry(id)
            f.preparer().run(WorkBudget(SyncClock { f.now }, 10))
            f.reopen()
            f.cloud[1] = f.cloud[1].copy(backupSource = "managed")
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
        }
    }

    @Test fun nestedAndEmptyDirectoriesUseIndividualDestinationsWithoutReadingFiles() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(file("one"), dir("Photos"), dir("Empty"))
            f.treeRows["Photos"] = listOf(file("large", SyncConfig.MULTIPART_MAX_BYTES + 1), dir("Nested"))
            f.treeRows["Nested"] = listOf(file("oversize", SyncConfig.RESUMABLE_MAX_BYTES + 1))
            f.treeRows["Empty"] = emptyList()
            val p = f.preparer(); val id = f.enqueue(p)
            assertFalse(p.run(WorkBudget.UNLIMITED))
            val jobs = f.jobs(id)
            assertEquals(3, jobs.size)
            assertEquals(4, f.creates)
            assertEquals(listOf(1L, 2L), jobs[0].destinationPath)
            assertEquals(listOf(1L, 2L, 3L), jobs[1].destinationPath)
            assertEquals(listOf(1L, 2L, 3L, 4L), jobs[2].destinationPath)
            assertEquals(UploadSizeClass.RESUMABLE, SyncConfig.uploadSizeClass(jobs[1].size!!))
            assertEquals(UploadSizeClass.TOO_LARGE, SyncConfig.uploadSizeClass(jobs[2].size!!))
            assertEquals(3, f.row(id).fileCount)
            val scans = f.scans
            f.reopen()
            assertFalse(f.preparer().run(WorkBudget.UNLIMITED))
            assertEquals(scans, f.scans)
            assertEquals(jobs, f.jobs(id))
        }
    }

    @Test fun lostCreateResponseAndProcessRestartReuseExistingFolder() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(file("one"))
            f.lostResponse = true
            val id = f.enqueue()
            assertTrue(f.preparer().run(WorkBudget.UNLIMITED))
            assertEquals(FolderUploadPreparation.WAITING, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
            f.reopen()
            assertFalse(f.preparer().run(WorkBudget.UNLIMITED))
            assertEquals(1, f.creates)
            assertEquals(1, f.jobs(id).size)
        }
    }

    @Test fun completelyEmptyTreeIsDurablyCompletedWithoutFakeFiles() = runBlocking {
        Fixture().use { f ->
            val id = f.enqueue()
            f.preparer().run(WorkBudget.UNLIMITED)
            f.reopen()
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertEquals(0, f.row(id).fileCount)
            assertTrue(f.jobs(id).isEmpty())
            assertEquals(1, f.creates)
        }
    }

    @Test fun transactionRollsBackOnInsertFailureAndHandoffIsIdempotent() = runBlocking {
        Fixture().use { f ->
            val id = f.enqueue()
            val dao = f.db.folderUploadDao()
            dao.activeState(id, FolderUploadPreparation.PREPARING)
            val job = ManualUploadJob("one", owner.serverUrl, owner.accountId, "content://file", "one", 3, null, null,
                2, false, operationId = id)
            try { dao.handoff(id, listOf(job, job)); fail("Duplicate primary key must fail") } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            assertEquals(FolderUploadPreparation.PREPARING, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
            assertTrue(dao.handoff(id, listOf(job)))
            f.reopen()
            assertFalse(f.db.folderUploadDao().handoff(id, listOf(job.copy(id = "other"))))
            assertEquals(1, f.jobs(id).size)
            assertEquals(0, f.db.folderUploadDao().retry(id))
        }
    }

    @Test fun cancellationDuringCreatePreventsHandoffAndRetryKeepsOperation() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(file("one"))
            val p = f.preparer(); val id = f.enqueue(p)
            f.beforeCreate = { p.cancel(id) }
            assertFalse(p.run(WorkBudget.UNLIMITED))
            assertTrue(f.jobs(id).isEmpty())
            assertEquals(FolderUploadPreparation.CANCELLED, f.row(id).state)
            f.beforeCreate = null
            p.retry(id)
            p.run(WorkBudget.UNLIMITED)
            assertEquals(1, f.creates)
            assertEquals(id, f.jobs(id).single().operationId)
            p.cancel(id)
            assertEquals(ManualUploadJob.CANCELLED, f.jobs(id).single().status)
        }
    }

    @Test fun unreadableDirectoryAndRevokedPermissionFailVisibly() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(dir("missing"))
            val id = f.enqueue()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
            f.readable = false
            f.preparer().retry(id)
            f.preparer().run(WorkBudget.UNLIMITED)
            assertTrue(f.row(id).error!!.contains("доступа"))
        }
    }

    @Test fun managedFolderAndForbiddenResponseAreTerminalButOutageRetries() = runBlocking {
        Fixture().use { f ->
            f.cloud += FolderDto(2, 1, "Trip", "USER", backupSource = "managed")
            val id = f.enqueue()
            val p = f.preparer()
            p.run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
            assertEquals(0, f.creates)
            f.cloud.removeAt(1)
            f.blocked = RemoteResult.HttpError(503, "Unavailable")
            p.retry(id)
            assertTrue(p.run(WorkBudget.UNLIMITED))
            assertEquals(FolderUploadPreparation.WAITING, f.row(id).state)
            f.blocked = RemoteResult.HttpError(403, "Forbidden")
            assertFalse(p.run(WorkBudget.UNLIMITED))
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
        }
    }

    @Test fun logoutOtherAccountAndConfirmedAddressRebindKeepOwnership() = runBlocking {
        Fixture().use { f ->
            val id = f.enqueue()
            f.account.value = null
            assertFalse(f.preparer().run(WorkBudget.UNLIMITED))
            f.account.value = owner.copy(accountId = "bob")
            assertTrue(f.preparer().observe().first().isEmpty())
            assertFalse(f.preparer().run(WorkBudget.UNLIMITED))
            f.preparer().cancel(id)
            assertEquals(FolderUploadPreparation.QUEUED, f.row(id).state)
            f.db.serverAddressDao().rebind(owner.serverUrl, "http://new/", owner.accountId)
            f.account.value = owner.copy(serverUrl = "http://new/")
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
            assertEquals("http://new/", f.row(id).serverUrl)
        }
    }
    @Test fun sharedTreeGrantSurvivesFileDismissalAndRevocationIsDetected() {
        val docs = LocalDocuments(context)
        docs.persistRead(tree)
        val first = docs.documentUri(tree, "root/one")
        val second = docs.documentUri(tree, "root/two")
        assertTrue(docs.hasBackgroundRead(first))
        docs.releaseRead(first)
        assertTrue(docs.hasBackgroundRead(tree))
        assertTrue(docs.hasBackgroundRead(second))
        docs.releaseRead(tree)
        assertTrue(docs.hasBackgroundRead(second))
        context.contentResolver.releasePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertFalse(docs.hasBackgroundRead(first))
    }

    @Test fun httpLostCreateReplyIsReconciledBeforeAnotherPost() = runBlocking {
        Fixture().use { f ->
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            try {
                val base = BaseUrlProvider(Mockito.mock(ru.tbcarus.photo_cloud_client.core.server.ServerPreferences::class.java))
                    .apply { baseUrl = server.url("/").toString() }
                val client = okhttp3.OkHttpClient()
                val remote = TransferRemote(ApiServiceFactory(base, client, client, client))
                fun json(body: String) = okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                val root = """{"id":1,"name":"Root","folderType":"ROOT"}"""
                val trip = """[{"id":2,"parentId":1,"name":"Trip","folderType":"USER"}]"""
                server.enqueue(json(root))
                server.enqueue(json("[]"))
                server.enqueue(json("""{"items":[],"hasNext":false}"""))
                server.enqueue(okhttp3.mockwebserver.MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
                val id = f.enqueue()
                assertTrue(f.preparer(remote).run(WorkBudget.UNLIMITED))
                f.reopen()
                server.enqueue(json(root))
                server.enqueue(json(trip))
                assertFalse(f.preparer(remote).run(WorkBudget.UNLIMITED))
                assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
                val requests = (1..server.requestCount).map { server.takeRequest() }
                assertEquals(1, requests.count { it.method == "POST" })
                assertEquals("/api/v1/folders", requests.first { it.method == "POST" }.path)
                assertEquals("/api/v1/folders/1/children", requests.last().path)
            } finally { server.shutdown() }
        }
    }

    @Test fun processStopsAfterPartialStructureAndPreparingRecoversAfterReopen() = runBlocking {
        Fixture().use { f ->
            f.treeRows["root"] = listOf(dir("Nested"))
            f.treeRows["Nested"] = listOf(file("one"))
            val id = f.enqueue()
            f.beforeCreate = { if (f.creates == 1) throw CancellationException("Process stopped") }
            try { f.preparer().run(WorkBudget.UNLIMITED); fail("Expected interruption") }
            catch (_: CancellationException) { }
            assertEquals(FolderUploadPreparation.PREPARING, f.row(id).state)
            assertTrue(f.jobs(id).isEmpty())
            f.reopen()
            f.beforeCreate = null
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(2, f.creates)
            assertEquals(1, f.jobs(id).size)
        }
    }

    @Test fun sessionControlStopsInFlightPreparationAndSameAccountCanResume() = runBlocking {
        Fixture().use { f ->
            val started = CompletableDeferred<Unit>()
            f.beforeCreate = { started.complete(Unit); awaitCancellation() }
            val p = f.preparer(); val id = f.enqueue(p)
            val running = launch { p.run(WorkBudget.UNLIMITED) }
            withTimeout(5_000) { started.await() }
            val pause = f.control.stop()
            withTimeout(5_000) { pause.await(); running.join() }
            assertEquals(FolderUploadPreparation.PREPARING, f.row(id).state)
            assertEquals(0, f.creates)
            f.control.resume()
            f.beforeCreate = null
            assertFalse(p.run(WorkBudget.UNLIMITED))
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
        }
    }

    @Test fun cancelledHandoffCannotInsertFilesEvenWhenPreparationAlreadyBuiltThem() = runBlocking {
        Fixture().use { f ->
            val id = f.enqueue()
            val dao = f.db.folderUploadDao()
            dao.activeState(id, FolderUploadPreparation.PREPARING)
            dao.cancel(id)
            assertFalse(dao.handoff(id, listOf(ManualUploadJob("one", owner.serverUrl, owner.accountId,
                "content://file", "one", 3, null, null, 2, false, operationId = id))))
            assertTrue(f.jobs(id).isEmpty())
        }
    }

    @Test fun pickerResultCannotBeEnqueuedForAnotherAccount() = runBlocking {
        Fixture().use { f ->
            f.account.value = owner.copy(accountId = "bob")
            try {
                f.preparer().enqueue(UploadDestination(1, true, "Root", listOf(1)), tree, owner)
                fail("Expected account check")
            } catch (_: IllegalStateException) { }
            assertTrue(f.db.folderUploadDao().observeAll().first().isEmpty())
        }
    }

    @Test fun existingFileConflictNeverOverwritesOrCreatesFolder() = runBlocking {
        Fixture().use { f ->
            f.cloudFiles = listOf(FileItemDto(id = 9, originalFilename = "Trip"))
            val id = f.enqueue()
            f.preparer().run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.FAILED, f.row(id).state)
            assertEquals(TransferManager.NAME_TAKEN_BY_FILE, f.row(id).error)
            assertEquals(0, f.creates)
        }
    }

    @Test fun disabledSourceInsideAutoUploadsIsWritableButContainerAndCameraAreNot() = runBlocking {
        Fixture().use { f ->
            f.cloud += FolderDto(2, 1, "AutoUploads", "AUTO_UPLOADS")
            f.cloud += FolderDto(3, 2, "Disabled", "USER")
            f.cloud += FolderDto(4, 1, "Camera", "CAMERA")
            val p = f.preparer()
            val allowed = p.enqueue(UploadDestination(3, false, "Disabled", listOf(1, 2, 3)), tree)
            val container = p.enqueue(UploadDestination(2, false, "AutoUploads", listOf(1, 2)), tree)
            val camera = p.enqueue(UploadDestination(4, false, "Camera", listOf(1, 4)), tree)
            p.run(WorkBudget.UNLIMITED)
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(allowed).state)
            assertEquals(FolderUploadPreparation.FAILED, f.row(container).state)
            assertEquals(FolderUploadPreparation.FAILED, f.row(camera).state)
            assertEquals(1, f.creates)
        }
    }

    @Test fun cancelInterruptsPendingRequestAndRetryWaitsForPreviousAttempt() = runBlocking {
        Fixture().use { f ->
            val started = CompletableDeferred<Unit>()
            f.beforeCreate = { started.complete(Unit); awaitCancellation() }
            val p = f.preparer(); val id = f.enqueue(p)
            val running = async { p.run(WorkBudget.UNLIMITED) }
            withTimeout(5_000) { started.await() }
            p.cancel(id)
            withTimeout(5_000) { assertFalse(running.await()) }
            assertEquals(0, f.creates)
            f.beforeCreate = null
            p.retry(id)
            assertFalse(p.run(WorkBudget.UNLIMITED))
            assertEquals(FolderUploadPreparation.COMPLETED, f.row(id).state)
        }
    }

}
