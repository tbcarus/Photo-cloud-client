package ru.tbcarus.photo_cloud_client.ui

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.auth.AuthRepository
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.*
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.server.*
import ru.tbcarus.photo_cloud_client.core.storage.*
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.*
import ru.tbcarus.photo_cloud_client.ui.components.ConnectionStatus
import ru.tbcarus.photo_cloud_client.ui.screens.network.NetworkViewModel
import java.io.IOException
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ServerAddressChangeTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: AppDatabase
    private lateinit var prefs: ServerPreferences
    private lateinit var provider: BaseUrlProvider
    private lateinit var auth: AuthRepository
    private lateinit var vm: NetworkViewModel
    private val server = MockWebServer()
    private val old = "http://192.0.2.1:8080/"
    private val storage = InMemoryTokenStorage(Tokens(jwt("alice"), "refresh"))
    private val control = TransferControl()
    private val manual = ManualUploadJob("job", old, "alice", "content://file", "one.bin", 100,
        null, 1, 7, false, checksum = "abc", sessionRequestId = "request", confirmedOffset = 40,
        status = ManualUploadJob.RUNNING, createdAt = 123, destinationName = "Trip", destinationPath = listOf(1, 7), operationId = java.util.UUID.randomUUID().toString())
    private val session = UploadSessionRecord("request", old, "alice", "MANUAL", "job", "content://file",
        7, "one.bin", 100, 1, false, "abc", "server-session", 40)
    private val preparation = FolderUploadPreparation("folder-operation", old, "alice", "content://tree", "Trip",
        7, false, "Destination", listOf(1, 7), state = FolderUploadPreparation.PREPARING)
    private val source = BackupSource(1, "source", "content://tree", "local", "remote", 9,
        old, "alice", RegistrationState.ACTIVE, null, SourceAccess.AVAILABLE, 123, 2, 0, 100)

    @Before fun setup(): Unit = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server.start()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        prefs = ServerPreferences(context).apply { database = dagger.Lazy { db } }
        prefs.saveConnection("", "")
        provider = BaseUrlProvider(prefs)
        val client = OkHttpClient()
        val api = ApiServiceFactory(provider, client, client, client).apply { transferControl = control }
        auth = AuthRepository(storage, provider, api).apply { transferControl = control }
        vm = NetworkViewModel(provider, prefs, ServerRepository(api), mock(PeriodicSyncCoordinator::class.java), auth)
        vm.uiState.first { it.initialized }
        prefs.saveConnection("192.0.2.1", "8080")
        provider.baseUrl = old
        db.manualUploadDao().insert(listOf(manual, manual.copy(id = "other", accountId = "bob"),
            manual.copy(id = "done", status = ManualUploadJob.COMPLETED)))
        db.uploadSessionDao().insert(session)
        db.uploadSessionDao().insert(session.copy(clientRequestId = "saf", sourceKind = "SAF", sourceId = "1", backupSource = "source"))
        db.backupSourceDao().insert(source)
        db.folderUploadDao().insert(preparation)
        db.folderUploadDao().insert(preparation.copy(operationId = "other-folder", accountId = "bob"))
    }

    @After fun close() { server.shutdown(); db.close(); Dispatchers.resetMain() }
    private fun ok() = MockResponse().setHeader("Content-Type", "application/json").setBody("""{"message":"ok"}""")
    private suspend fun change() {
        vm.onIpChange("127.0.0.1")
        vm.onPortChange(server.port.toString())
        vm.testConnection()
        withTimeout(10000) { vm.uiState.first { !it.isLoading } }
    }

    @Test fun verifiedAddressMovesOnlySameAccountWithoutChangingIdentityOrProgress() = runBlocking {
        prefs.saveManualDestination(old, "alice", listOf(1, 7))
        server.enqueue(ok()); server.enqueue(ok())
        change()
        assertEquals(ConnectionStatus.SUCCESS, vm.uiState.value.connectionStatus)
        val url = "http://127.0.0.1:${server.port}/"
        assertEquals(listOf(1L, 7L), prefs.manualDestination(url, "alice"))
        assertEquals(manual.copy(serverUrl = url), db.manualUploadDao().get("job"))
        assertEquals(preparation.copy(serverUrl = url), db.folderUploadDao().get(preparation.operationId))
        assertEquals(old, db.folderUploadDao().get("other-folder")!!.serverUrl)
        assertEquals(old, db.manualUploadDao().get("other")!!.serverUrl)
        assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("done")!!.status)
        assertEquals(session.copy(serverUrl = url), db.uploadSessionDao().get("request"))
        assertEquals(url, db.uploadSessionDao().get("saf")!!.serverUrl)
        assertEquals(source.copy(serverUrl = url), db.backupSourceDao().get(1))
        val restarted = BaseUrlProvider(ServerPreferences(context).apply { database = dagger.Lazy { db } })
        assertEquals(url, restarted.reload())
        assertEquals(2, server.requestCount)
    }

    @Test fun unreachableCandidateDoesNotChangeQueuesOrPreferences() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        change()
        assertEquals(ConnectionStatus.ERROR, vm.uiState.value.connectionStatus)
        assertUnchanged()
        assertEquals(1, server.requestCount)
    }

    @Test fun rejectedAuthorizationKeepsCurrentTokensAndQueues() = runBlocking {
        val initial = storage.getTokens()
        server.enqueue(ok()); server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":"INVALID_REFRESH_TOKEN"}"""))
        change()
        assertEquals(ConnectionStatus.ERROR, vm.uiState.value.connectionStatus)
        assertUnchanged()
        assertEquals(initial, storage.getTokens())
    }

    @Test fun refreshForAnotherAccountCannotRebindOrReplaceCurrentTokens() = runBlocking {
        val initial = storage.getTokens()
        server.enqueue(ok()); server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"accessToken":"${jwt("bob")}","refreshToken":"other"}"""))
        change()
        assertEquals(ConnectionStatus.ERROR, vm.uiState.value.connectionStatus)
        assertUnchanged()
        assertEquals(initial, storage.getTokens())
    }

    @Test fun sameAccountRefreshUsesCandidateAddressAndPersistsRotation() = runBlocking {
        val access = jwt("alice", 2)
        server.enqueue(ok()); server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"accessToken":"$access","refreshToken":"rotated"}"""))
        server.enqueue(ok())
        change()
        assertEquals(ConnectionStatus.SUCCESS, vm.uiState.value.connectionStatus)
        assertEquals(Tokens(access, "rotated"), storage.getTokens())
        assertEquals("http://127.0.0.1:${server.port}/", db.manualUploadDao().get("job")!!.serverUrl)
    }

    @Test fun accountChangedWhileAuthorizingCannotMovePreviousQueue() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/test/auth") storage.saveTokens(Tokens(jwt("bob"), "bob-refresh"))
                return ok()
            }
        }
        change()
        assertEquals(ConnectionStatus.ERROR, vm.uiState.value.connectionStatus)
        assertUnchanged()
    }

    @Test fun failedSessionUpdateRollsBackSourcesAndManualQueue() = runBlocking {
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_rebind BEFORE UPDATE ON upload_sessions BEGIN SELECT RAISE(ABORT, 'interrupted'); END")
        try { db.serverAddressDao().rebind(old, "http://new/", "alice"); fail() }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertUnchanged()
    }

    @Test fun journalRecoversAfterFailureBeforeRoomCommit() = runBlocking { recoverJournal(false) }
    @Test fun journalRecoversIdempotentlyAfterRoomCommit() = runBlocking { recoverJournal(true) }

    private suspend fun recoverJournal(commitFirst: Boolean) {
        val real = db.serverAddressDao()
        val interrupted = object : ServerAddressDao() {
            override suspend fun sources(oldUrl: String, newUrl: String, account: String) = Unit
            override suspend fun manual(oldUrl: String, newUrl: String, account: String) = Unit
            override suspend fun folders(oldUrl: String, newUrl: String, account: String) = Unit
            override suspend fun sessions(oldUrl: String, newUrl: String, account: String) = Unit
            override suspend fun rebind(oldUrl: String, newUrl: String, account: String) {
                if (commitFirst) real.rebind(oldUrl, newUrl, account)
                throw IOException("Simulated process interruption")
            }
        }
        val brokenDb = mock(AppDatabase::class.java)
        `when`(brokenDb.serverAddressDao()).thenReturn(interrupted)
        prefs.database = dagger.Lazy { brokenDb }
        try { prefs.rebindConnection("127.0.0.1", server.port.toString(), old, "alice"); fail() }
        catch (_: IOException) { }
        val restored = ServerPreferences(context).apply { database = dagger.Lazy { db } }
        val url = "http://127.0.0.1:${server.port}/"
        assertEquals(url, BaseUrlProvider(restored).reload())
        assertEquals(manual.copy(serverUrl = url), db.manualUploadDao().get("job"))
        assertEquals(preparation.copy(serverUrl = url), db.folderUploadDao().get(preparation.operationId))
        assertEquals(old, db.folderUploadDao().get("other-folder")!!.serverUrl)
        assertEquals(session.copy(serverUrl = url), db.uploadSessionDao().get("request"))
        assertEquals(url, BaseUrlProvider(restored).reload())
    }

    private suspend fun assertUnchanged() {
        assertEquals(old, provider.reload())
        assertEquals(manual, db.manualUploadDao().get("job"))
        assertEquals(session, db.uploadSessionDao().get("request"))
        assertEquals(source, db.backupSourceDao().get(1))
        assertEquals(preparation, db.folderUploadDao().get(preparation.operationId))
    }
    private fun jwt(user: String, version: Int = 1): String = "e30." +
        Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"$user","version":$version}""".toByteArray()) + ".test"
}
