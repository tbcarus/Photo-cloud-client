package ru.tbcarus.photo_cloud_client

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.auth.AuthRepository
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.storage.*
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.UploadSessionRecord
import ru.tbcarus.photo_cloud_client.transfer.*

/** Только отдельный эмулятор и явно переданные порты локального тестового Server через разрешённый адрес хоста эмулятора 10.0.2.2. */
@RunWith(AndroidJUnit4::class)
class ServerAddressAndLogoutTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun port(name: String): String = requireNotNull(InstrumentationRegistry.getArguments().getString(name)).also {
        require(it.toInt() in 1024..65535 && it != "8080")
    }
    private class Storage : TokenStorage {
        override val tokensFlow = MutableStateFlow<Tokens?>(null)
        override fun getTokens() = tokensFlow.value
        override fun saveTokens(tokens: Tokens) { tokensFlow.value = tokens }
        override fun clear() { tokensFlow.value = null }
        override fun replaceIf(expected: Tokens, replacement: Tokens?) = tokensFlow.compareAndSet(expected, replacement)
    }

    @Test fun addressRebindAndRestartPreserveQueuesOnAndroid(): Unit = runBlocking {
        val firstPort = port("oldPort")
        val nextPort = port("newPort")
        val oldUrl = "http://10.0.2.2:$firstPort/"
        val newUrl = "http://10.0.2.2:$nextPort/"
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val prefs = ServerPreferences(context).apply { database = dagger.Lazy { db } }
            prefs.saveConnection("10.0.2.2", firstPort)
            val provider = BaseUrlProvider(prefs).apply { reload() }
            val client = OkHttpClient()
            val api = ApiServiceFactory(provider, client, client, client)
            val auth = AuthRepository(Storage(), provider, api)
            auth.saveTokens(auth.login("ui021@example.test", "test-password").getOrThrow())
            val account = requireNotNull(auth.verifyAddress(newUrl))
            val source = BackupSource(1, "source", "content://test/tree", "local", "remote", 9, oldUrl,
                account, RegistrationState.ACTIVE, null, SourceAccess.AVAILABLE, 1)
            db.backupSourceDao().insert(source)
            val job = ManualUploadJob("job", oldUrl, account, "content://test/file", "file.bin", 100,
                null, 1, 7, false, checksum = "a".repeat(64), sessionRequestId = "request", confirmedOffset = 40,
                status = ManualUploadJob.RUNNING, createdAt = 1, operationId = "logout")
            db.manualUploadDao().insert(listOf(job, job.copy(id = "other", accountId = "other-account"),
                job.copy(id = "done", status = ManualUploadJob.COMPLETED)))
            val session = UploadSessionRecord("request", oldUrl, account, "MANUAL", "job", job.uri,
                7, job.name, 100, 1, false, job.checksum!!, "server-session", 40)
            db.uploadSessionDao().insert(session)
            prefs.rebindConnection("10.0.2.2", nextPort, oldUrl, account)
            assertEquals(job.copy(serverUrl = newUrl), db.manualUploadDao().get("job"))
            assertEquals(session.copy(serverUrl = newUrl), db.uploadSessionDao().get("request"))
            assertEquals(source.copy(serverUrl = newUrl), db.backupSourceDao().get(1))
            assertEquals(oldUrl, db.manualUploadDao().get("other")!!.serverUrl)
            assertEquals(ManualUploadJob.COMPLETED, db.manualUploadDao().get("done")!!.status)
            val restarted = ServerPreferences(context).apply { database = dagger.Lazy { db } }
            assertEquals(newUrl, BaseUrlProvider(restarted).reload())
        } finally { db.close() }
    }

    @Test fun logoutStopsRegisteredTransfersAndLoginEnablesNewRun(): Unit = runBlocking {
        val prefs = ServerPreferences(context)
        val provider = BaseUrlProvider(prefs).apply { baseUrl = "http://10.0.2.2:${port("oldPort")}/" }
        val client = OkHttpClient()
        val control = TransferControl()
        val api = ApiServiceFactory(provider, client, client, client).apply { transferControl = control }
        val auth = AuthRepository(Storage(), provider, api).apply { transferControl = control }
        val tokens = auth.login("ui021@example.test", "test-password").getOrThrow()
        auth.saveTokens(tokens)
        val started = CompletableDeferred<Unit>()
        val active = launch(Dispatchers.IO) { control.run { started.complete(Unit); awaitCancellation() } }
        started.await()
        auth.logout().getOrThrow()
        withTimeout(5000) { active.join() }
        assertTrue(active.isCancelled)
        assertNull(auth.getTokens())
        try { control.run { fail("Logged-out worker must not start") }; fail() }
        catch (_: TransferControl.Stopped) { }
        auth.saveTokens(auth.login("ui021@example.test", "test-password").getOrThrow())
        assertEquals(42, control.run { 42 })
    }
}
