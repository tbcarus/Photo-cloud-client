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
import org.junit.Assert.assertTrue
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
        val directory = File(context.getExternalFilesDir(null), "ui041").apply { mkdirs() }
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
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        canvas.drawCircle(320f, 200f, 110f, Paint().apply { this.color = Color.WHITE })
        resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    private fun seedPickerDownload(name: String) {
        val resolver = context.contentResolver
        resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "_display_name = ?", arrayOf(name))
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }))
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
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
            compose.onNodeWithContentDescription("Выбрать файлы через системный диалог").assertExists()
            compose.onNodeWithText("Разрешения в настройках Android").assertExists()
            compose.onNodeWithText("В облаке").performClick()
            waitFor(hasTestTag("library-grid"))
        }
    }

    @Test fun localFoldersSelectionDestinationAndQueue() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi071") == "true")
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        context.contentResolver.delete(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "relative_path = ?", arrayOf("DCIM/UI04/"))
        context.contentResolver.delete(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "relative_path = ?", arrayOf("DCIM/UI04/"))
        seedPhoto("Pictures/UI04/", "Blue.jpg", Color.rgb(45, 114, 180))
        seedPhoto("Pictures/UI04/", "Green.jpg", Color.rgb(40, 145, 95))
        seedPhoto("Pictures/UI04/", "Light.jpg", Color.WHITE)
        seedPhoto("Pictures/ZZZ1/", "Extra1.jpg", Color.LTGRAY)
        seedPhoto("Pictures/ZZZ2/", "Extra2.jpg", Color.DKGRAY)
        val orange = seedPhoto("DCIM/UI04/", "Orange.jpg", Color.rgb(215, 125, 45))
        context.contentResolver.loadThumbnail(orange, android.util.Size(256, 256), null).recycle()
        for (permission in listOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO)) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        }
        runBlocking {
            val preferences = ServerPreferences(context)
            preferences.saveConnection("10.0.2.2", port)
            preferences.saveManualDestination("http://10.0.2.2:$port/", "ui03a@example.test", emptyList())
        }
        runBlocking { ServerPreferences(context).savePhoneFolderViewMode(ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode.TILES_3) }
        val broken = seedPhoto("Pictures/NoCover/", "Unavailable.jpg", Color.GRAY)
        context.contentResolver.openOutputStream(broken, "wt")!!.use { it.write(byteArrayOf(1, 2, 3)) }
        seedPickerDownload("Picker-UI071.jpg")
        val started = System.currentTimeMillis()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Email") or hasTestTag("library-grid"))
            if (compose.onAllNodes(hasText("Email")).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
                compose.onNodeWithText("Password").performTextInput("test-password")
                compose.onNodeWithText("Login").performClick()
            }
            waitFor(hasTestTag("library-grid"))
            screenshot("00-cloud")
            compose.onNodeWithText("На телефоне").performClick()
            waitFor(hasText("Pictures/UI04", substring = true))
            compose.onNodeWithTag("phone-folders-3").assertExists()
            waitFor(hasContentDescription("Папка без обложки") and hasAnyAncestor(hasTestTag("tile-NoCover")))
            compose.ui07Screenshot("phone-duplicate-folders")
            compose.onNodeWithTag("phone-folders-3").performScrollToIndex(0)
            waitFor(hasText("DCIM/UI04", substring = true))
            compose.onNodeWithText("DCIM/UI04", substring = true).assertExists()
            compose.onAllNodes(hasText("external_primary", substring = true)).assertCountEquals(0)
            screenshot("01-folders")
            compose.onNodeWithContentDescription("Представление медиапапок").performClick()
            compose.onNodeWithText("Плитки в 2 столбца").performClick()
            waitFor(hasTestTag("phone-folders-2"))
            compose.onNodeWithTag("phone-folders-2").performScrollToIndex(4)
            compose.ui07Screenshot("phone-duplicate-folders")
            compose.onNodeWithContentDescription("Представление медиапапок").performClick()
            compose.onNodeWithText("Список").performClick()
            waitFor(hasTestTag("phone-folders-list"))
            screenshot("01b-list")
            scenario.recreate()
            waitFor(hasTestTag("phone-folders-list"))
            compose.onNodeWithContentDescription("Выбрать файлы через системный диалог").performClick()
            compose.waitUntil(30_000) {
                instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith(".documentsui") == true
            }
            var document: android.view.accessibility.AccessibilityNodeInfo? = null
            compose.waitUntil(30_000) {
                document = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Picker-UI071.jpg")
                    ?.firstOrNull { it.text?.toString() == "Picker-UI071.jpg" }
                document != null
            }
            var target = requireNotNull(document)
            while (!target.isClickable) target = requireNotNull(target.parent)
            org.junit.Assert.assertTrue(target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Загрузить сюда") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Загрузить сюда").performClick()
            waitFor(hasText("Добавлено в очередь: 1 файл"))
            runBlocking {
                withTimeout(20_000) {
                    ru.tbcarus.photo_cloud_client.core.db.AppDatabase.getInstance(context).manualUploadDao().observeAll()
                        .first { jobs -> jobs.any { it.createdAt >= started && it.name == "Picker-UI071.jpg" } }
                }
            }
            waitFor(hasTestTag("phone-folders-list"))
            compose.onNodeWithText("Pictures/UI04", substring = true).performClick()
            waitFor(hasTestTag("tile-Blue.jpg"))
            screenshot("02-gallery")
            compose.onNodeWithTag("tile-Blue.jpg").performClick()
            waitFor(hasContentDescription("Закрыть"))
            compose.onNodeWithContentDescription("Закрыть").performClick()
            compose.onNodeWithTag("tile-Clip.mp4").performClick()
            waitFor(hasContentDescription("Закрыть"))
            compose.onNodeWithContentDescription("Закрыть").performClick()
            compose.onNodeWithTag("tile-Blue.jpg").performTouchInput { longClick() }
            compose.onNodeWithText("Выбрано: 1").assertExists()
            compose.onNodeWithTag("tile-Green.jpg").performClick()
            compose.onNodeWithTag("tile-Clip.mp4").performClick()
            compose.onNodeWithText("Выбрано: 3").assertExists()
            compose.onNodeWithContentDescription("Снять выделение: Blue.jpg").performClick()
            compose.onNodeWithText("Выбрано: 2").assertExists()
            compose.onNodeWithContentDescription("Выбрать: Blue.jpg").performClick()
            compose.onNodeWithText("Выбрано: 3").assertExists()
            compose.onNodeWithTag("tile-Light.jpg").performClick()
            compose.onNodeWithText("Выбрано: 4").assertExists()
            screenshot("03-selection")
            compose.onNodeWithTag("tile-Light.jpg").performClick()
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
            waitFor(hasText("Добавлено в очередь: 3 файла"))
            screenshot("05-queued")
            val galleryWithSnackbar = compose.onNodeWithTag("tile-Blue.jpg").fetchSemanticsNode().boundsInRoot
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Добавлено в очередь: 3 файла")).fetchSemanticsNodes().isEmpty() }
            assertEquals(galleryWithSnackbar, compose.onNodeWithTag("tile-Blue.jpg").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithTag("tile-Blue.jpg").performTouchInput { longClick() }
            compose.onNodeWithText("Загрузить в облако").performClick()
            waitFor(hasText("В облаке / Документы"))
            compose.onNodeWithText("Отмена").performClick()
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            runBlocking {
                val jobs = withTimeout(60_000) {
                    ru.tbcarus.photo_cloud_client.core.db.AppDatabase.getInstance(context).manualUploadDao().observeAll().first { jobs ->
                        jobs.filter { it.createdAt >= started }.let { selected -> selected.size == 4 && selected.all { it.status == "COMPLETED" || it.status == "FAILED" } }
                    }
                }.filter { it.createdAt >= started }
                assertEquals(jobs.toString(), listOf("COMPLETED", "COMPLETED", "COMPLETED", "COMPLETED"), jobs.map { it.status })
            }
        }
    }

    @Test fun systemPickerReturnsSelectedFileToQueue() {
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        seedPickerDownload("Picker-UI071.jpg")
        listOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO).forEach {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it)
        }
        runBlocking { ServerPreferences(context).saveConnection("10.0.2.2", port) }
        val started = System.currentTimeMillis()
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("Email") or hasTestTag("library-grid"))
            if (compose.onAllNodes(hasText("Email")).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
                compose.onNodeWithText("Password").performTextInput("test-password")
                compose.onNodeWithText("Login").performClick()
            }
            waitFor(hasTestTag("library-grid"))
            compose.onNodeWithText("На телефоне").performClick()
            waitFor(hasContentDescription("Выбрать файлы через системный диалог"))
            compose.onNodeWithContentDescription("Выбрать файлы через системный диалог").performClick()
            compose.waitUntil(30_000) {
                instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith(".documentsui") == true
            }
            var document: android.view.accessibility.AccessibilityNodeInfo? = null
            compose.waitUntil(30_000) {
                document = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Picker-UI071.jpg")
                    ?.firstOrNull { it.text?.toString() == "Picker-UI071.jpg" }
                document != null
            }
            var target = requireNotNull(document)
            while (!target.isClickable) target = requireNotNull(target.parent)
            assertTrue(target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            waitFor(hasText("Загрузить сюда") and isEnabled())
            compose.onNodeWithText("Загрузить сюда").performClick()
            waitFor(hasText("Добавлено в очередь: 1 файл"))
            runBlocking {
                withTimeout(20_000) {
                    ru.tbcarus.photo_cloud_client.core.db.AppDatabase.getInstance(context).manualUploadDao().observeAll()
                        .first { jobs -> jobs.any { it.createdAt >= started && it.name == "Picker-UI071.jpg" } }
                }
            }
        }
    }

    /** Запускать после основного сценария и принудительного завершения приложения на тестовом AVD. */
    @Test fun folderModeSurvivesProcessRestart() {
        require(InstrumentationRegistry.getArguments().getString("restartPhase") == "true")
        assertEquals(ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode.LIST,
            runBlocking { ServerPreferences(context).phoneFolderViewMode().first() })
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("library-grid"))
            compose.onNodeWithText("На телефоне").performClick()
            waitFor(hasTestTag("phone-folders-list"))
        }
    }
}
