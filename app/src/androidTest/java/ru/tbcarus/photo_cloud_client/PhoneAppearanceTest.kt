package ru.tbcarus.photo_cloud_client

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import java.io.File

/** Только новый изолированный эмулятор и fixturePort, никогда рабочий Server. */
@RunWith(AndroidJUnit4::class)
class PhoneAppearanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) {
            try { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            catch (_: IllegalStateException) { false }
        }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        android.os.SystemClock.sleep(500)
        val directory = File(context.getExternalFilesDir(null), "ui04").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try { File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }

    private fun seedPhoto(path: String, name: String, color: Int): android.net.Uri {
        val resolver = context.contentResolver
        resolver.delete(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "relative_path = ? AND _display_name = ?", arrayOf(path, name))
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, path)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        canvas.drawCircle(320f, 200f, 110f, Paint().apply { this.color = Color.WHITE })
        resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        return uri
    }

    /** Две фазы запускаются отдельно; между ними сеть включается и эмулятор перезагружается. */
    @Test fun enqueueOfflineBeforeReboot() {
        require(InstrumentationRegistry.getArguments().getString("offlinePhase") == "true")
        val kept = seedPhoto("Pictures/Recovery/", "Recovery.jpg", Color.CYAN)
        val removed = seedPhoto("Pictures/Recovery/", "Removed.jpg", Color.MAGENTA)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                androidx.lifecycle.ViewModelProvider(activity)[ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel::class.java]
                    .uploadFiles(ru.tbcarus.photo_cloud_client.transfer.UploadDestination(3, false), listOf(kept, removed))
            }
            runBlocking {
                withTimeout(20_000) {
                    ru.tbcarus.photo_cloud_client.core.db.AppDatabase.getInstance(context).manualUploadDao().observeAll()
                        .first { jobs -> jobs.count { it.name in listOf("Recovery.jpg", "Removed.jpg") && it.status == "QUEUED" } == 2 }
                }
            }
            context.contentResolver.delete(removed, null, null)
        }
    }

    @Test fun resumeQueueAfterReboot() {
        require(InstrumentationRegistry.getArguments().getString("rebootPhase") == "true")
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                val jobs = withTimeout(90_000) {
                    ru.tbcarus.photo_cloud_client.core.db.AppDatabase.getInstance(context).manualUploadDao().observeAll()
                        .first { jobs -> jobs.any { it.name == "Recovery.jpg" && it.status == "COMPLETED" } &&
                            jobs.any { it.name == "Removed.jpg" && it.status == "FAILED" } }
                }
                org.junit.Assert.assertTrue(jobs.first { it.name == "Removed.jpg" }.error?.isNotEmpty() == true)
                context.contentResolver.openInputStream(android.net.Uri.parse(jobs.first { it.name == "Recovery.jpg" }.uri))!!.use {
                    org.junit.Assert.assertTrue(it.read() >= 0)
                }
            }
        }
    }

    /** Запускать отдельно после отзыва READ_MEDIA_IMAGES/VIDEO через adb только на UI04 AVD. */
    @Test fun deniedMediaAccessDoesNotBlockCloud() {
        require(InstrumentationRegistry.getArguments().getString("deniedAccess") == "true")
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("library-grid"))
            compose.onNodeWithText("На телефоне").performClick()
            waitFor(hasText("Доступ ограничен: показаны только доступные фото и видео."))
            compose.onNodeWithText("Выбрать через системный диалог").assertExists()
            compose.onNodeWithText("Разрешения в настройках Android").assertExists()
            compose.onNodeWithText("В облаке").performClick()
            waitFor(hasTestTag("library-grid"))
        }
    }

    @Test fun localFoldersSelectionDestinationAndQueue() {
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        seedPhoto("Pictures/UI04/", "Blue.jpg", Color.rgb(45, 114, 180))
        seedPhoto("Pictures/UI04/", "Green.jpg", Color.rgb(40, 145, 95))
        seedPhoto("DCIM/UI04/", "Orange.jpg", Color.rgb(215, 125, 45))
        for (permission in listOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO)) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        }
        runBlocking {
            val preferences = ServerPreferences(context)
            preferences.saveConnection("10.0.2.2", port)
            preferences.saveManualDestination("http://10.0.2.2:$port/", "ui03a@example.test", emptyList())
        }
        val started = System.currentTimeMillis()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Email") or hasTestTag("library-grid"))
            if (compose.onAllNodes(hasText("Email")).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
                compose.onNodeWithText("Password").performTextInput("test-password")
                compose.onNodeWithText("Login").performClick()
            }
            waitFor(hasTestTag("library-grid"))
            compose.onNodeWithText("На телефоне").performClick()
            waitFor(hasText("external_primary/Pictures/UI04/", substring = true))
            screenshot("01-folders")
            compose.onNodeWithText("external_primary/Pictures/UI04/", substring = true).performClick()
            waitFor(hasTestTag("tile-Blue.jpg"))
            screenshot("02-gallery")
            compose.onNodeWithTag("tile-Blue.jpg").performClick()
            waitFor(hasContentDescription("Закрыть"))
            compose.onNodeWithContentDescription("Закрыть").performClick()
            compose.onNodeWithTag("tile-Clip.mp4").performClick()
            waitFor(hasContentDescription("Закрыть"))
            compose.onNodeWithContentDescription("Закрыть").performClick()
            compose.onNodeWithTag("tile-Blue.jpg").performTouchInput { longClick() }
            compose.onNodeWithTag("tile-Green.jpg").performClick()
            compose.onNodeWithTag("tile-Clip.mp4").performClick()
            compose.onNodeWithText("Выбрано: 3").assertExists()
            screenshot("03-selection")
            compose.onNodeWithText("В облаке").performClick()
            waitFor(hasTestTag("library-grid"))
            compose.onNodeWithText("На телефоне").performClick()
            waitFor(hasText("Выбрано: 3"))
            compose.onNodeWithText("Загрузить в облако").performClick()
            waitFor(hasText("Документы"))
            compose.onNodeWithText("Документы").performClick()
            compose.waitUntil(30_000) { compose.onAllNodes(hasText("В облаке / Документы")).fetchSemanticsNodes().isNotEmpty() }
            screenshot("04-destination")
            compose.onNodeWithText("Загрузить сюда").performClick()
            waitFor(hasText("Добавлено в очередь: 3"))
            screenshot("05-queued")
            compose.onNodeWithTag("tile-Blue.jpg").performTouchInput { longClick() }
            compose.onNodeWithText("Загрузить в облако").performClick()
            waitFor(hasText("В облаке / Документы"))
            compose.onNodeWithText("Отмена").performClick()
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            runBlocking {
                val jobs = withTimeout(60_000) {
                    ru.tbcarus.photo_cloud_client.core.db.AppDatabase.getInstance(context).manualUploadDao().observeAll().first { jobs ->
                        jobs.filter { it.createdAt >= started }.let { selected -> selected.size == 3 && selected.all { it.status == "COMPLETED" || it.status == "FAILED" } }
                    }
                }.filter { it.createdAt >= started }
                assertEquals(jobs.toString(), listOf("COMPLETED", "COMPLETED", "COMPLETED"), jobs.map { it.status })
            }
        }
    }
}
