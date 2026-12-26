package ru.tbcarus.photo_cloud_client.transfer

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.ResumableUpload
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ManualUploadGroupingTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val alice = BackupAccount("http://server/", "alice")
    private val destination = UploadDestination(7, false, "Поездка", listOf(1, 4, 7))

    private inner class Fixture {
        val name = "group-${UUID.randomUUID().toString().take(8)}.db"
        var db = AppDatabase.build(context, name)
        val account = MutableStateFlow<BackupAccount?>(alice)
        val released = mutableListOf<String>()
        var beforePersist: (() -> Unit)? = null
        val docs = object : LocalDocuments(context) {
            override fun persistRead(uri: Uri) { beforePersist?.invoke() }
            override fun releaseRead(uri: Uri) { released += uri.toString() }
            override fun releaseTreeRead(uri: Uri) { released += treePermissionUri(uri).toString() }
            override fun describe(uri: Uri) = LocalFile(uri, uri.lastPathSegment, 10, "image/jpeg")
            override fun lastModified(uri: Uri): Long = 1
        }
        val accounts = object : BackupAccountProvider(Mockito.mock(BaseUrlProvider::class.java), Mockito.mock(TokenStorage::class.java)) {
            override suspend fun current() = account.value
            override fun observe(): Flow<BackupAccount?> = account
        }
        fun queue() = ManualUploadQueue(db.manualUploadDao(), accounts, docs, Mockito.mock(TransferRemote::class.java),
            Mockito.mock(ResumableUpload::class.java), Mockito.mock(ManualUploadScheduler::class.java), db.folderUploadDao(), db.backupSourceDao())
        suspend fun jobs() = db.manualUploadDao().observeAll().first()
        fun close() { db.close(); context.deleteDatabase(name) }
    }

    @Test fun fiftyFilesTwoLaunchesAndConcurrentOperationsKeepFifoAndSurviveReopen() = runBlocking {
        val f = Fixture()
        try {
            val queue = f.queue()
            val uris = (1..50).map { Uri.parse("content://test/$it") }
            queue.enqueue(destination, uris)
            queue.enqueue(destination, uris)
            coroutineScope { (1..4).map { async(Dispatchers.Default) { queue.enqueue(destination, uris) } }.awaitAll() }
            val jobs = f.jobs()
            assertEquals(300, jobs.size)
            assertEquals(300, jobs.map { it.id }.distinct().size)
            assertEquals(300, jobs.map { it.createdAt }.distinct().size)
            assertEquals(List(6) { 50 }, jobs.groupBy { it.operationId }.values.map { it.size })
            jobs.chunked(50).forEach { group ->
                assertEquals(1, group.map { it.operationId }.distinct().size)
                assertEquals(uris.map { it.toString() }, group.map { it.uri })
            }
            jobs.forEach { UUID.fromString(it.operationId); assertEquals(destination.name, it.destinationName); assertEquals(destination.path, it.destinationPath) }
            assertEquals(jobs.first().id, f.db.manualUploadDao().next(alice.serverUrl, alice.accountId)?.id)
            f.db.close(); f.db = AppDatabase.build(context, f.name)
            assertEquals(jobs, f.jobs())
        } finally { f.close() }
    }

    @Test fun individualDestinationsRetryAndCancelKeepIdentityAndSnapshots() = runBlocking {
        val f = Fixture()
        try {
            val queue = f.queue()
            val op = UUID.randomUUID()
            val other = UploadDestination(9, false, "Вложенная", listOf(1, 4, 7, 9))
            queue.enqueue(listOf(ManualUploadInput(Uri.parse("content://test/one"), destination),
                ManualUploadInput(Uri.parse("content://test/two"), other)), operationId = op)
            val original = f.jobs()
            assertTrue(original.all { it.operationId == op.toString() })
            assertEquals(listOf(7L, 9L), original.map { it.folderId })
            assertEquals(other.path, original[1].destinationPath)
            val dao = f.db.manualUploadDao()
            dao.setStatus(original[0].id, ManualUploadJob.FAILED)
            queue.retry(original[0].id)
            assertEquals(original[0].copy(status = ManualUploadJob.RETRY_PENDING), dao.get(original[0].id))
            dao.retryReady(original[0].id, original[0].name, 10, "image/jpeg", 1)
            assertEquals(original[0], dao.get(original[0].id))
            queue.cancel(original[1].id)
            queue.dismiss(original[1].id)
            assertEquals(original[1].copy(status = ManualUploadJob.CANCELLED), dao.get(original[1].id))
            assertEquals(2, f.jobs().size)
            queue.cancel(original[0].id)
            assertEquals(ManualUploadCategory.FINISHED, queue.observeOperations().first().single().category)
            queue.dismissOperation(op.toString())
            assertTrue(f.jobs().isEmpty())
            assertEquals(2, f.released.size)
        } finally { f.close() }
    }

    @Test fun bulkCleanupPreservesMixedGroupsAndReleasesLastUri() = runBlocking {
        val f = Fixture()
        try {
            val queue = f.queue()
            val shared = Uri.parse("content://test/shared")
            repeat(4) { queue.enqueue(destination, listOf(shared, Uri.parse("content://test/$it"))) }
            val groups = f.jobs().chunked(2)
            val dao = f.db.manualUploadDao()
            groups[0].forEach { dao.setStatus(it.id, ManualUploadJob.COMPLETED) }
            dao.setStatus(groups[1][0].id, ManualUploadJob.COMPLETED)
            dao.setStatus(groups[1][1].id, ManualUploadJob.FAILED)
            dao.setStatus(groups[2][0].id, ManualUploadJob.COMPLETED)
            f.account.value = alice.copy(accountId = "bob")
            queue.enqueue(destination, listOf(shared))
            val bob = f.jobs().last()
            dao.setStatus(bob.id, ManualUploadJob.COMPLETED)
            f.account.value = alice
            queue.dismissCompletedOperations()
            assertEquals(7, f.jobs().size)
            assertEquals(listOf("content://test/0"), f.released)
            queue.dismiss(groups[1][1].id)
            assertEquals(1, queue.observeOperations().first().first { it.operationId == groups[1][0].operationId }.total)
            queue.dismissCompletedOperations()
            assertEquals(5, f.jobs().size)
            assertFalse(shared.toString() in f.released)
            groups.drop(2).flatten().forEach { queue.cancel(it.id) }
            queue.dismissCompletedOperations()
            assertEquals(listOf(bob.copy(status = ManualUploadJob.COMPLETED)), f.jobs())
            assertFalse(shared.toString() in f.released)
            f.account.value = alice.copy(accountId = "bob")
            queue.dismiss(bob.id)
            assertEquals(1, f.released.count { it == shared.toString() })
        } finally { f.close() }
    }

    @Test fun pendingStatesBlockCleanupAndFinishedGroupClearsTogether() = runBlocking {
        val f = Fixture()
        try {
            val queue = f.queue()
            val pending = listOf(ManualUploadJob.QUEUED, ManualUploadJob.RUNNING, ManualUploadJob.VERIFYING,
                ManualUploadJob.UNCERTAIN, ManualUploadJob.CANCEL_PENDING, ManualUploadJob.RETRY_PENDING, ManualUploadJob.FAILED)
            pending.forEachIndexed { index, status ->
                queue.enqueue(destination, listOf(Uri.parse("content://test/$index-a"), Uri.parse("content://test/$index-b")))
                val pair = f.jobs().takeLast(2)
                f.db.manualUploadDao().setStatus(pair[0].id, ManualUploadJob.COMPLETED)
                f.db.manualUploadDao().setStatus(pair[1].id, status)
                queue.dismiss(pair[0].id)
                queue.dismissOperation(pair[0].operationId)
            }
            val original = f.jobs()
            queue.dismissCompletedOperations()
            assertEquals(14, original.size)
            assertEquals(original, f.jobs())
            assertTrue(f.released.isEmpty())
            queue.enqueue(destination, listOf(Uri.parse("content://test/done-a"), Uri.parse("content://test/done-b")))
            val finished = f.jobs().takeLast(2)
            finished.forEach { f.db.manualUploadDao().setStatus(it.id, ManualUploadJob.COMPLETED) }
            queue.dismiss(finished[0].id)
            assertEquals(original, f.jobs())
            assertEquals(finished.map { it.uri }.toSet(), f.released.toSet())
        } finally { f.close() }
    }

    @Test fun logoutLoginAndServerRebindPreserveGroupsAndSessionMetadata() = runBlocking {
        val f = Fixture()
        try {
            val queue = f.queue()
            queue.enqueue(destination, listOf(Uri.parse("content://test/one")))
            val dao = f.db.manualUploadDao()
            val job = f.jobs().single()
            dao.setStatus(job.id, ManualUploadJob.RUNNING)
            dao.setSessionRequestId(job.id, "same-request")
            dao.setOffset(job.id, 5)
            val persisted = f.jobs().single()
            f.account.value = null
            assertTrue(queue.observeOperations().first().isEmpty())
            queue.dismissCompletedOperations()
            f.account.value = alice.copy(accountId = "bob")
            assertTrue(queue.observeOperations().first().isEmpty())
            f.account.value = alice
            assertEquals(persisted, queue.observeOperations().first().single().jobs.single())
            val newUrl = "http://changed/"
            f.db.serverAddressDao().rebind(alice.serverUrl, newUrl, alice.accountId)
            assertTrue(queue.observeOperations().first().isEmpty())
            f.account.value = alice.copy(serverUrl = newUrl)
            assertEquals(persisted.copy(serverUrl = newUrl), queue.observeOperations().first().single().jobs.single())
        } finally { f.close() }
    }

    @Test fun folderHistoryClearsAtomicallyAndRetainsTreeForOtherAccountsAndChildren() = runBlocking {
        val f = Fixture()
        try {
            val tree = "content://test/tree/root"
            val child = "content://test/tree/root/document/child"
            val folders = f.db.folderUploadDao()
            val queue = f.queue()
            val prep = FolderUploadPreparation("tree-op", alice.serverUrl, alice.accountId, tree, "Root", 7, false,
                "Поездка", listOf(1, 7), state = FolderUploadPreparation.PREPARING)
            folders.insert(prep)
            val file = ManualUploadJob("tree-file", alice.serverUrl, alice.accountId, child, "x", 1, null, null,
                8, false, status = ManualUploadJob.COMPLETED, operationId = prep.operationId)
            folders.handoff(prep.operationId, listOf(file))
            val other = file.copy(id = "other", operationId = "other", accountId = "bob", status = ManualUploadJob.QUEUED)
            f.db.manualUploadDao().insert(listOf(other))
            queue.dismissOperation(prep.operationId)
            assertNull(folders.get(prep.operationId))
            assertNull(f.db.manualUploadDao().get(file.id))
            assertTrue(f.released.isEmpty())
            f.account.value = alice.copy(accountId = "bob")
            queue.cancel(other.id)
            queue.dismissOperation(other.operationId)
            assertTrue(tree in f.released)
        } finally { f.close() }
    }

    @Test fun folderCleanupPreservesErrorsAndAutomaticSources() = runBlocking {
        val f = Fixture()
        try {
            val tree = "content://test/tree/root"
            val folders = f.db.folderUploadDao()
            val queue = f.queue()
            val prep = FolderUploadPreparation("tree-op", alice.serverUrl, alice.accountId, tree, "Root", 7, false,
                "Поездка", listOf(1, 7), state = FolderUploadPreparation.PREPARING)
            folders.insert(prep)
            val file = ManualUploadJob("tree-file", alice.serverUrl, alice.accountId, "$tree/document/child", "x", 1,
                null, null, 8, false, status = ManualUploadJob.FAILED, operationId = prep.operationId)
            folders.handoff(prep.operationId, listOf(file))
            queue.dismissCompletedOperations()
            assertNotNull(folders.get(prep.operationId))
            assertNotNull(f.db.manualUploadDao().get(file.id))
            f.db.backupSourceDao().insert(BackupSource(sourceUuid = "auto", treeUri = tree, localName = "Root",
                serverName = "Root", serverRootFolderId = 8, serverUrl = "other-server", accountId = "bob",
                registrationState = RegistrationState.ACTIVE, registrationError = null,
                accessState = SourceAccess.AVAILABLE, createdAt = 1))
            queue.cancel(file.id)
            queue.dismissCompletedOperations()
            assertNull(folders.get(prep.operationId))
            assertTrue(f.released.isEmpty())
        } finally { f.close() }
    }

    @Test fun concurrentEnqueueAndCleanupNeverReleaseNewConsumersGrant() = runBlocking {
        val f = Fixture()
        try {
            val queue = f.queue()
            val uri = Uri.parse("content://test/shared")
            queue.enqueue(destination, listOf(uri))
            val old = f.jobs().single()
            f.db.manualUploadDao().setStatus(old.id, ManualUploadJob.COMPLETED)
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val proceed = CompletableDeferred<Unit>()
                f.beforePersist = {
                    entered.complete(Unit)
                    runBlocking { withTimeout(5_000) { proceed.await() } }
                }
                val enqueue = async(Dispatchers.IO) { queue.enqueue(destination, listOf(uri)) }
                withTimeout(5_000) { entered.await() }
                // Новый потребитель уже получает grant, но его запись ещё не видна в Room.
                val cleanup = async(start = CoroutineStart.UNDISPATCHED) { queue.dismissOperation(old.operationId) }
                try { assertNull(withTimeoutOrNull(200) { cleanup.await() }) }
                finally { proceed.complete(Unit) }
                enqueue.await()
                cleanup.await()
            }
            assertEquals(1, f.jobs().size)
            assertTrue(f.released.isEmpty())
        } finally { f.close() }
    }

    @Test fun emptyTreeHistoryReleasesExactlyOneGrantWithoutFileJobs() = runBlocking {
        val f = Fixture()
        try {
            val tree = "content://test/tree/root"
            val dao = f.db.folderUploadDao()
            dao.insert(FolderUploadPreparation("empty", alice.serverUrl, alice.accountId, tree, "Empty", 7, false,
                "Поездка", listOf(1, 7), state = FolderUploadPreparation.PREPARING))
            assertTrue(dao.handoff("empty", emptyList()))
            assertTrue(f.jobs().isEmpty())
            f.queue().dismissCompletedOperations()
            assertNull(dao.get("empty"))
            assertEquals(listOf(tree), f.released)
        } finally { f.close() }
    }
}
