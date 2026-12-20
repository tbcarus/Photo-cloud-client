package ru.tbcarus.photo_cloud_client

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.transfer.*
import java.io.File

@RunWith(AndroidJUnit4::class)
class TransfersNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun back() = compose.onNodeWithContentDescription("Назад").performClick()
    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "ui05d3").apply { mkdirs() }
        compose.waitUntil(10_000) {
            val window = instrumentation.uiAutomation.rootInActiveWindow
            val systemDialog = window?.findAccessibilityNodeInfosByText("System UI isn't responding")?.isNotEmpty() == true
            if (systemDialog) {
                var button = window?.findAccessibilityNodeInfosByText("Wait")?.firstOrNull()
                while (button != null && !button.isClickable) button = button.parent
                button?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            }
            !systemDialog
        }
        android.os.SystemClock.sleep(500)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try { File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
    @Test fun navigationActionsAndHistory() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("isolatedUi05d3") == "true")
        val port = requireNotNull(args.getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val url = "http://10.0.2.2:$port/"
        runBlocking { ServerPreferences(context).saveConnection("10.0.2.2", port) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Email"))
            compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
            compose.onNodeWithText("Password").performTextInput("test-password")
            compose.onNodeWithText("Login").performClick()
            waitFor(hasTestTag("backup-summary"))
            screenshot("09-files-without-transfers")
            compose.onNodeWithTag("backup-summary").performClick()
            compose.onNodeWithTag("activity-Передачи").performClick()
            waitFor(hasText("Нет передач"))
            screenshot("01-empty")
            val db = AppDatabase.getInstance(context)
            fun job(id: Int, op: String, status: String) = ManualUploadJob("$op-$id", url, "ui03a@example.test",
                "content://fixture/$id", "Фото $id.jpg", 100, "image/jpeg", null, 4, false,
                status = status, error = if (status == ManualUploadJob.FAILED) "Исходный файл недоступен" else null,
                operationId = op, destinationName = "Поездка", destinationPath = listOf(1, 4), createdAt = System.currentTimeMillis() - 600_000 + id)
            runBlocking {
                db.manualUploadDao().insert((1..50).map { job(it, "fifty", if (it <= 32) ManualUploadJob.COMPLETED else ManualUploadJob.QUEUED) })
                db.manualUploadDao().insert(listOf(job(101, "errors", ManualUploadJob.FAILED), job(102, "errors", ManualUploadJob.RUNNING)))
                db.manualUploadDao().insert(listOf(job(201, "finished", ManualUploadJob.COMPLETED).copy(name = "Готово.jpg")))
                db.folderUploadDao().insert(FolderUploadPreparation("tree", url, "ui03a@example.test", "content://fixture/tree/root",
                    "Архив поездки", 1, true, "Облако", listOf(1), state = FolderUploadPreparation.PREPARING))
            }
            waitFor(hasText("Требуют внимания"))
            screenshot("02-mixed")
            compose.onNodeWithText("Архив поездки").performScrollTo().performClick()
            waitFor(hasText("Отменить подготовку"))
            screenshot("03-preparation")
            compose.onNodeWithText("Отменить подготовку").performClick()
            waitFor(hasText("Подготовка отменена"))
            back()
            compose.onNodeWithText("Сохранено 32 из 50 файлов").performScrollTo().performClick()
            waitFor(hasText("Подробности передачи"))
            screenshot("04-fifty-details")
            scenario.recreate()
            waitFor(hasText("Сохранено 32 из 50 файлов"))
            compose.onNodeWithText("Открыть в облаке").performScrollTo().performClick()
            waitFor(hasTestTag("tile-Фото.jpg"))
            screenshot("08-files-indicator")
            compose.onNodeWithText("Требуют внимания: 1", substring = true).performClick()
            waitFor(hasText("Требуют внимания"))
            compose.onNodeWithText("Ошибок: 1", substring = true).performClick()
            waitFor(hasText("Ошибка: Исходный файл недоступен"))
            screenshot("05-error-details")
            compose.onAllNodesWithContentDescription("Действия с файлом").onFirst().performClick()
            screenshot("05a-error-menu")
            compose.onNodeWithText("Повторить").assertExists()
            compose.onNodeWithText("Отменить загрузку").assertExists()
            compose.onNodeWithText("Удалить запись").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Ошибка: Исходный файл недоступен").fetchSemanticsNodes().isEmpty() }
            back()
            compose.onNodeWithText("Завершённые (2)", substring = true).performScrollTo().performClick()
            compose.onNodeWithText("Очистить завершённые").performScrollTo()
            screenshot("06-history")
            compose.onNodeWithText("Очистить завершённые").performClick()
            compose.waitUntil(10_000) { runBlocking { db.folderUploadDao().get("tree") == null } }
            runBlocking {
                assertEquals(50, db.manualUploadDao().operation(url, "ui03a@example.test", "fifty").size)
                assertTrue(db.manualUploadDao().operation(url, "ui03a@example.test", "finished").isEmpty())
            }
            back()
            waitFor(hasTestTag("activity-Передачи"))
            lateinit var library: ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel
            scenario.onActivity { library = androidx.lifecycle.ViewModelProvider(it)[ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel::class.java] }
            val file = library.uiState.value.files.first { it.id == 10L }
            scenario.onActivity { library.download(file) }
            compose.waitUntil(30_000) { library.transferState.value is TransferState.AwaitingDestination }
            val awaiting = library.transferState.value as TransferState.AwaitingDestination
            compose.waitUntil(15_000) { scenario.state == androidx.lifecycle.Lifecycle.State.CREATED }
            // ActivityScenario.recreate принудительно требует RESUMED, пока DocumentsUI держит Activity остановленной.
            val recreated = java.util.concurrent.atomic.AtomicBoolean(false)
            val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
            val callback = androidx.test.runner.lifecycle.ActivityLifecycleCallback { activity, stage ->
                if (activity is MainActivity && stage == androidx.test.runner.lifecycle.Stage.CREATED) recreated.set(true)
            }
            monitor.addLifecycleCallback(callback)
            try {
                scenario.onActivity { it.recreate() }
                compose.waitUntil(15_000) { recreated.get() }
            } finally { monitor.removeLifecycleCallback(callback) }
            assertEquals(awaiting.id, (library.transferState.value as TransferState.AwaitingDestination).id)
            screenshot("07c-system-picker-after-recreation")
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            repeat(3) {
                if (library.transferState.value is TransferState.AwaitingDestination) {
                    automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    android.os.SystemClock.sleep(500)
                }
            }
            compose.waitUntil(10_000) { library.transferState.value is TransferState.Finished }
            assertTrue((library.transferState.value as TransferState.Finished).cancelled)
            compose.onNodeWithText("Настройки").performClick()
            scenario.onActivity { library.download(file) }
            compose.waitUntil(30_000) { library.transferState.value is TransferState.AwaitingDestination }
            fun saveNode(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.isClickable && node.isEnabled && node.text?.toString()?.lowercase() in listOf("save", "сохранить")) return node
                for (i in 0 until node.childCount) saveNode(node.getChild(i))?.let { return it }
                return null
            }
            compose.waitUntil(15_000) { saveNode(automation.rootInActiveWindow) != null }
            saveNode(automation.rootInActiveWindow)!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            compose.waitUntil(30_000) { library.transferState.value is TransferState.Finished }
            assertEquals(file.originalFilename, (library.transferState.value as TransferState.Finished).savedName)
        }
    }
}
