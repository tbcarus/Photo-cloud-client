package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.storage.InMemoryTokenStorage
import ru.tbcarus.photo_cloud_client.core.storage.Tokens
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Настоящий HTTP: отмена до снятия серверного барьера, без ожидания сетевого таймаута. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P052HttpCancellationTest {
    @Test fun multipartRetryIsCancelledAndAdmissionCanBeReused() = exercise("multipart")
    @Test fun precheckCancellationDoesNotMeanMissing() = exercise("precheck")
    @Test fun cameraCheckCancellationDoesNotMeanMissing() = exercise("check")

    private fun exercise(path: String) = runBlocking {
        // Изолированные данные и реальные HTTP-вызовы текущего теста.
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val media = FakeMediaStore.install(context)
        shadowOf(context).grantPermissions(mediaReadPermission)
        val image = media.add(FakeMediaStore.Image(1, "p052".toByteArray(), 1_700_000_001L))
        val checksum = FakeMediaStore.sha256(image.bytes)
        val status = if (path == "multipart") MediaFileStatus.PENDING_UPLOAD else MediaFileStatus.CHECKSUM_READY
        db.mediaFileDao().insert(FakeMediaStore.row(image, status, checksum))
        // Барьеры подтверждают начало нужного запроса и удерживают его ответ.
        val started = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val requests = AtomicInteger()
        val calls = CopyOnWriteArrayList<Call>()
        val server = MockWebServer()
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) { calls += call }
            }).build()
        val receipt = if (path == "multipart") """{"id":91,"checksum":"$checksum"}"""
            else """{"existing":["$checksum"],"missing":[]}"""
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Первая multipart-попытка принята, но ответ теряется; повтор — штатный код Repository.
                val number = requests.incrementAndGet()
                if (path == "multipart" && number == 1) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                started.countDown()
                check(answer.await(30, TimeUnit.SECONDS))
                return MockResponse().setBody(receipt).setHeader("Content-Type", "application/json")
            }
        }
        server.start()
        try {
            // Синтетический аккаунт и общий допуск не связаны с рабочим приложением.
            val preferences = ServerPreferences(context) // Настройки только тестового Context.
            preferences.saveConnection("127.0.0.1", server.port.toString())
            val base = BaseUrlProvider(preferences).apply { reload() }
            val api = ApiServiceFactory(base, client, client, client)
            val tokens = InMemoryTokenStorage().apply { saveTokens(Tokens(accessTokenFor("p052"), "fixture")) }
            val accounts = BackupAccountProvider(base, tokens)
            val check = CameraCheckRepository(context, db, api, MediaStreamOpener(context), accounts,
                mock(SyncScheduler::class.java), tokens)
            val admission = UploadAdmission(db.uploadSessionDao())
            val uploader = FileUploadRepository(db.mediaFileDao(), api, MediaStreamOpener(context)).apply {
                this.admission = admission
                backupPause = AutomaticBackupPause(ServerPreferences(context))
            }
            val precheck = ChecksumPrecheckRepository(db.mediaFileDao(), api)
            if (path == "check") {
                val account = accounts.current()!! // Назначение ручной сверки.
                db.cameraCheckDao().put(CameraCheck(runId = "p052", state = CameraCheckState.RUNNING,
                    stage = CameraCheckStage.SERVER, serverUrl = account.serverUrl, accountId = account.accountId,
                    cameraFolderId = 2, startedAt = 1))
                db.cameraCheckDao().snapshotItems()
            }
            suspend fun runPath(): Any =
                when (path) {
                    "multipart" -> uploader.uploadPendingCameraFiles(2)
                    "precheck" -> precheck.runCameraPrecheck(2)
                    else -> check.checkOnServer(2, WorkBudget.UNLIMITED)
                }
            val work = launch(Dispatchers.IO) { runPath() } // Корутинный владелец HTTP.
            assertTrue(started.await(15, TimeUnit.SECONDS))
            withTimeout(2_000) { work.cancelAndJoin() }
            assertTrue(calls.last().isCanceled())
            assertEquals(if (path == "multipart") 2 else 1, requests.get())
            assertEquals(if (path == "multipart") MediaFileStatus.UPLOADING else status,
                db.mediaFileDao().getByUri(image.uri.toString())!!.status)
            if (path == "check") assertEquals(1, db.cameraCheckDao().countAwaitingServer())
            // Даже пока сервер держит поздний ответ, допуск уже можно передать следующему файлу.
            withTimeout(2_000) { admission.acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED)!!.release() }
            answer.countDown()
            // Штатное восстановление UPLOADING и повтор незавершённой сверки дают подтверждённый успех.
            withTimeout(10_000) { runPath() }
            assertEquals(MediaFileStatus.SYNCED, db.mediaFileDao().getByUri(image.uri.toString())!!.status)
            assertEquals(if (path == "multipart") 3 else 2, requests.get())
            // Обычная HTTP-ошибка не является отменой и не доказывает отсутствия копии.
            db.mediaFileDao().resetStatus(MediaFileStatus.SYNCED, status)
            if (path == "check") {
                val previous = db.cameraCheckDao().get()!! // Новый запуск с тем же назначением.
                db.cameraCheckDao().put(previous.copy(state = CameraCheckState.RUNNING, stage = CameraCheckStage.SERVER))
                db.cameraCheckDao().deleteItems()
                db.cameraCheckDao().snapshotItems()
            }
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse().setResponseCode(503)
                }
            }
            val failure = withTimeout(10_000) { runPath() } // Штатный ответ об ошибке.
            when (path) {
                "multipart" -> assertTrue(failure is UploadOutcome.Error)
                "precheck" -> assertTrue(failure is ChecksumPrecheckOutcome.Error)
                else -> {
                    assertEquals(CameraCheckError.SERVER_ERROR, db.cameraCheckDao().get()!!.error)
                    assertEquals(1, db.cameraCheckDao().countAwaitingServer())
                }
            }
            assertEquals(status, db.mediaFileDao().getByUri(image.uri.toString())!!.status)
            assertEquals(if (path == "multipart") 4 else 3, requests.get())
        } finally {
            answer.countDown()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            db.close()
        }
    }
}
