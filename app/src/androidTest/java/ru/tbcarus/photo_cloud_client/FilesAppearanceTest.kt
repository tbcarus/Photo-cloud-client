package ru.tbcarus.photo_cloud_client

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import java.io.File

/** Запускается только на отдельном эмуляторе с ui03a-server.py и явно заданным портом. */
@RunWith(AndroidJUnit4::class)
class FilesAppearanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        // Снимок SurfaceFlinger должен успеть получить кадр, уже проверенный в дереве Compose.
        android.os.SystemClock.sleep(1_000)
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "ui03a1").apply { mkdirs() }
        instrumentation.uiAutomation.takeScreenshot().useBitmap { bitmap ->
            File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun selectView(label: String) {
        compose.onNodeWithContentDescription("Представление файлов").performClick()
        compose.onNodeWithText(label).performClick()
    }

    // Отдельный запуск instrumentation после am force-stop проверяет новый процесс приложения.
    @Test fun persistedModeAfterProcessRestart() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("library-list"))
            compose.onNodeWithContentDescription("Представление файлов").performClick()
            compose.onNodeWithText("Список").assertIsSelected()
            compose.onNodeWithText("Список").performClick()
        }
    }

    @Test fun filesNavigationAndScreenshots() {
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        runBlocking { ServerPreferences(instrumentation.targetContext).saveConnection("10.0.2.2", port) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Email"))
            compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
            compose.onNodeWithText("Password").performTextInput("test-password")
            compose.onNodeWithText("Login").performClick()
            waitFor(hasTestTag("library-grid"))
            compose.onNodeWithTag("tile-Camera").assertExists()
            compose.onNodeWithTag("backup-summary").assertExists()
            compose.onNodeWithText("Photo Cloud").assertDoesNotExist()
            compose.onNodeWithTag("library-path").assertTextEquals("Корень")
            screenshot("root-3")
            selectView("Плитки в 2 столбца")
            screenshot("root-2")
            runBlocking { assertEquals(LibraryViewMode.TILES_2, ServerPreferences(instrumentation.targetContext).libraryViewMode().first()) }
            scenario.recreate()
            waitFor(hasTestTag("tile-Поездка"))
            compose.onNodeWithContentDescription("Представление файлов").performClick()
            compose.onNodeWithText("Плитки в 2 столбца").assertIsSelected()
            compose.onNodeWithText("Плитки в 3 столбца").performClick()

            compose.onNodeWithTag("tile-Пустая папка").performClick()
            waitFor(hasText("Папка пуста"))
            compose.onNodeWithContentDescription("К родительской папке").performClick()
            waitFor(hasTestTag("tile-Поездка"))
            compose.onNodeWithTag("tile-Поездка").performClick()
            waitFor(hasTestTag("file-icon-13"))
            screenshot("folder-3")
            selectView("Список")
            compose.onNodeWithTag("library-list").assertExists()
            screenshot("folder-list")

            for ((name, close) in listOf("Фото.jpg" to "Закрыть просмотр", "Видео.mp4" to "Закрыть видео", "Билеты.pdf" to "Закрыть документ")) {
                compose.onNodeWithText(name).performClick()
                waitFor(hasContentDescription(close))
                compose.onNodeWithContentDescription(close).performClick()
                compose.onNodeWithText("Корень / Поездка", substring = true).assertExists()
                compose.onNodeWithTag("library-list").assertExists()
            }
            compose.onNodeWithContentDescription("К родительской папке").performClick()
            waitFor(hasText("Доступно мне"))
            compose.onNodeWithText("Доступно мне").performClick()
            waitFor(hasText("Вам пока ничего не предоставили.", substring = true))
            compose.onNodeWithContentDescription("К моим файлам").performClick()
            waitFor(hasContentDescription("Предоставлено мной"))
            compose.onNodeWithContentDescription("Предоставлено мной").performClick()
            waitFor(hasText("Вы пока никому не предоставили доступ.", substring = true))
            compose.onNodeWithContentDescription("К моим файлам").performClick()
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithTag("backup-summary").performClick()
            compose.onNodeWithTag("library-list").assertDoesNotExist()
            compose.onNodeWithContentDescription("Файлы", useUnmergedTree = true).performClick()
            waitFor(hasTestTag("library-list"))

            compose.onNodeWithContentDescription("Добавить").performClick()
            compose.onNodeWithText("Загрузить файлы").assertIsEnabled()
            compose.onNodeWithText("Загрузить папку").assertIsEnabled()
            compose.onNodeWithText("Создать папку").performClick()
            compose.onNodeWithText("Имя").performTextInput("Создано на тесте")
            compose.onNodeWithText("Создать", useUnmergedTree = true).performClick()
            waitFor(hasText("Создано на тесте"))
        }
    }
}

private inline fun android.graphics.Bitmap.useBitmap(block: (android.graphics.Bitmap) -> Unit) {
    try { block(this) } finally { recycle() }
}


