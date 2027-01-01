package ru.tbcarus.photo_cloud_client.transfer

import android.app.Application
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.ResumableUpload
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P052PermissionTest {
    // Синтетические URI и аккаунты: тест не обращается к рабочему провайдеру.
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val tree = Uri.parse("content://p052/tree/root")
    private val child = Uri.parse("content://p052/tree/root/document/root%2Fchild")
    private val unrelated = Uri.parse("content://p052/tree/other")
    private val grants = java.util.concurrent.ConcurrentHashMap.newKeySet<Uri>()
    private val released = mutableListOf<Uri>()
    private var beforeRelease: () -> Unit = {}
    private val docs = object : LocalDocuments(context) {
        override fun persistRead(uri: Uri) { grants += treePermissionUri(uri) }
        override fun releaseTreeRead(uri: Uri) { beforeRelease(); grants -= uri; released += uri }
        override fun describe(uri: Uri) = LocalFile(uri, "child.jpg", 3, "image/jpeg")
        override fun lastModified(uri: Uri): Long = 1
    }
    private val account = BackupAccount("http://p052/", "first")
    private val accounts = object : BackupAccountProvider(mock(BaseUrlProvider::class.java), mock(TokenStorage::class.java)) {
        override suspend fun current() = account
        override fun observe() = flowOf(account)
    }
    private val control = TransferControl() // Один замок для всех владельцев разрешений.
    private val queue = ManualUploadQueue(db.manualUploadDao(), accounts, docs, mock(TransferRemote::class.java),
        mock(ResumableUpload::class.java), mock(ManualUploadScheduler::class.java), db.folderUploadDao(), db.backupSourceDao())
        .apply { transferControl = control }
    private val sources = BackupSourceRepository(db.backupSourceDao(), mock(BackupSourceRemote::class.java),
        mock(SourceAccessChecker::class.java), accounts, mock(FolderBackupScheduler::class.java))
        .apply { transferControl = control; manualQueue = queue }

    @After fun close() { db.close() }

    @Test fun twoSelectionsAndReplacementReleaseOnlyLastConsumer() = runBlocking {
        queue.select("one", listOf(tree))
        queue.select("two", listOf(child))
        queue.select("unrelated", listOf(unrelated))
        queue.releaseSelection("one")
        assertTrue(tree in grants)
        queue.select("two", listOf(unrelated))
        assertFalse(tree in grants)
        assertTrue(unrelated in grants)
        queue.releaseSelection("two")
        assertTrue(unrelated in grants)
        queue.releaseSelection("unrelated")
        queue.releaseSelection("unrelated")
        assertEquals(listOf(tree, unrelated), released)
    }

    @Test fun handoffAndForeignAccountPreparationKeepTreeBeforeFirstJob() = runBlocking {
        queue.select("screen", listOf(child))
        // Подготовка другого сервера и аккаунта удерживает дерево ещё без файлов.
        db.folderUploadDao().insert(FolderUploadPreparation("prep", "http://other/", "second", tree.toString(),
            "root", 1, true, "Root", listOf(1)))
        queue.enqueue(UploadDestination(1, true), listOf(child))
        queue.releaseSelection("screen")
        assertTrue(released.isEmpty())
        val job = db.manualUploadDao().observeAll().first().single() // Сохранённый владелец.
        queue.cancel(job.id)
        queue.dismiss(job.id)
        assertTrue(released.isEmpty())
        db.folderUploadDao().cancel("prep")
        control.permissions {
            val candidates = db.folderUploadDao().clearFinished("prep", "http://other/", "second")
            queue.releaseUnused(candidates)
        }
        assertEquals(listOf(tree), released)
    }

    @Test fun failedRegistrationRetainsGrantUntilFinalCancelAndRespectsPendingSource() = runBlocking {
        queue.select("screen", listOf(tree))
        fun source(id: String, state: RegistrationState) = BackupSource(sourceUuid = id, treeUri = tree.toString(),
            localName = "root", serverName = "root", serverRootFolderId = null, serverUrl = "http://other/",
            accountId = id, registrationState = state, registrationError = null,
            accessState = SourceAccess.AVAILABLE, createdAt = 1)
        val failed = db.backupSourceDao().insert(source("failed", RegistrationState.REGISTRATION_FAILED))
        val pending = db.backupSourceDao().insert(source("pending", RegistrationState.PENDING_REGISTRATION))
        queue.releaseSelection("screen")
        sources.cancelFailed(failed)
        sources.cancelFailed(pending)
        assertTrue(tree in grants)
        assertNotNull(db.backupSourceDao().get(pending))
        db.backupSourceDao().markNotRegistered(pending, RegistrationState.REGISTRATION_FAILED, "rejected")
        sources.cancelFailed(pending)
        sources.cancelFailed(pending)
        assertEquals(listOf(tree), released)
    }

    @Test fun acquisitionCannotInterleaveWithCheckAndRelease() = runBlocking {
        // Отзыв остановлен внутри общей критической секции.
        val releasing = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        beforeRelease = { releasing.countDown(); check(proceed.await(5, TimeUnit.SECONDS)) }
        queue.select("old", listOf(tree))
        val removal = launch(Dispatchers.IO) { queue.releaseSelection("old") }
        assertTrue(releasing.await(5, TimeUnit.SECONDS))
        val acquisition = launch(Dispatchers.IO) { queue.select("new", listOf(child)) }
        try {
            delay(100)
            assertFalse(acquisition.isCompleted)
        } finally { proceed.countDown() }
        withTimeout(5_000) { removal.join(); acquisition.join() }
        assertTrue(tree in grants)
        assertEquals(listOf(tree), released)
    }

    @Test fun alreadyRevokedGrantDoesNotCrashAndCanBeGrantedAgain() = runBlocking {
        queue.select("screen", listOf(tree))
        grants.clear() // Моделирование отзыва системой вне процесса приложения.
        beforeRelease = { throw SecurityException("already revoked") }
        queue.releaseSelection("screen")
        queue.releaseSelection("screen")
        beforeRelease = {}
        queue.select("screen", listOf(child))
        assertTrue(tree in grants)
        queue.releaseSelection("screen")
        assertFalse(tree in grants)
    }
}

