package ru.tbcarus.photo_cloud_client

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import java.io.File

/** Только отдельный чистый эмулятор и ui03a-server.py --gallery на случайном порту. */
@RunWith(AndroidJUnit4::class)
class GalleryAppearanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val preferences get() = ServerPreferences(instrumentation.targetContext)

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun selectView(label: String) {
        compose.onNodeWithContentDescription("Представление файлов").performClick()
        compose.onNodeWithText(label).performClick()
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        android.os.SystemClock.sleep(1_000)
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "ui03b").apply { mkdirs() }
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }

    @Test fun galleryNavigationSelectionAndScreenshots() {
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        runBlocking {
            assertEquals(LibraryViewMode.TILES_3, preferences.libraryViewMode().first())
            assertEquals(LibraryViewMode.GALLERY, preferences.libraryViewMode(true).first())
            preferences.saveConnection("10.0.2.2", port)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Email"))
            compose.onNodeWithText("Email").performTextInput("ui03b@example.test")
            compose.onNodeWithText("Password").performTextInput("test-password")
            compose.onNodeWithText("Login").performClick()
            waitFor(hasTestTag("tile-Camera"))
            compose.onNodeWithTag("tile-Camera").performClick()
            waitFor(hasTestTag("tile-Фото 00000.jpg"))
            compose.onNodeWithContentDescription("Представление файлов").performClick()
            compose.onNodeWithText("Галерея").assertIsSelected()
            screenshot("view-menu")
            compose.onNodeWithText("Галерея").performClick()
            screenshot("camera-gallery")
            repeat(3) { compose.onNodeWithTag("library-grid").performTouchInput { swipeUp() } }
            compose.waitForIdle()
            val visible = compose.onAllNodes(hasContentDescription("Фото ", substring = true)).fetchSemanticsNodes()[4]
            val photoTag = visible.config[androidx.compose.ui.semantics.SemanticsProperties.TestTag]
            val position = visible.boundsInRoot
            compose.onNodeWithTag(photoTag).performClick()
            waitFor(hasContentDescription("Закрыть просмотр"))
            compose.onNodeWithContentDescription("Закрыть просмотр").performClick()
            assertEquals(position, compose.onNodeWithTag(photoTag).fetchSemanticsNode().boundsInRoot)
            repeat(3) { compose.onNodeWithTag("library-grid").performTouchInput { swipeUp() } }
            selectView("Плитки в 2 столбца")
            compose.onNodeWithContentDescription("К родительской папке").performClick()
            waitFor(hasTestTag("tile-Поездка"))
            compose.onNodeWithContentDescription("Представление файлов").performClick()
            compose.onNodeWithText("Плитки в 3 столбца").assertIsSelected()
            compose.onNodeWithText("Плитки в 3 столбца").performClick()
            compose.onNodeWithTag("tile-Поездка").performClick()
            waitFor(hasTestTag("file-icon-13"))
            selectView("Галерея")
            compose.onNodeWithTag("tile-Вложенная папка").assertExists()
            compose.onNodeWithTag("tile-Фото.jpg").assertExists()
            compose.onNodeWithTag("file-icon-11", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("file-icon-13", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("Билеты.pdf").assertExists()
            compose.onNodeWithText("Фото.jpg").assertDoesNotExist()
            screenshot("mixed-gallery")
            compose.onNodeWithTag("tile-Фото.jpg").performTouchInput { longClick() }
            compose.onNodeWithText("Выбрано: 1").assertExists()
            compose.onNodeWithContentDescription("Действия").performClick()
            compose.onNodeWithText("Скачать").assertIsEnabled()
            compose.onNodeWithText("Переименовать").assertIsEnabled()
            compose.onNodeWithText("Переименовать").performClick()
            waitFor(hasText("Имя"))
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithTag("tile-Фото.jpg").performTouchInput { longClick() }
            compose.onNodeWithTag("tile-Видео.mp4").performClick()
            compose.onNodeWithText("Выбрано: 2").assertExists()
            compose.onNodeWithText("Копировать").assertIsEnabled()
            screenshot("gallery-selection")
            compose.onNodeWithContentDescription("Закрыть выделение").performClick()
            for ((name, close) in listOf("Фото.jpg" to "Закрыть просмотр", "Видео.mp4" to "Закрыть видео", "Билеты.pdf" to "Закрыть документ")) {
                compose.onNodeWithTag("tile-$name").performClick()
                waitFor(hasContentDescription(close))
                compose.onNodeWithContentDescription(close).performClick()
            }
            compose.onNodeWithTag("tile-Вложенная папка").performClick()
            waitFor(hasText("Папка пуста"))
            compose.onNodeWithContentDescription("К родительской папке").performClick()
            waitFor(hasTestTag("tile-Фото.jpg"))
            selectView("Список")
            scenario.recreate()
            waitFor(hasTestTag("library-list"))
            runBlocking {
                assertEquals(LibraryViewMode.LIST, preferences.libraryViewMode().first())
                assertEquals(LibraryViewMode.TILES_2, preferences.libraryViewMode(true).first())
            }
        }
    }

    @Test fun independentModesAfterProcessRestart() {
        runBlocking {
            assertEquals(LibraryViewMode.LIST, preferences.libraryViewMode().first())
            assertEquals(LibraryViewMode.TILES_2, preferences.libraryViewMode(true).first())
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("library-list"))
            compose.onNodeWithText("Camera", substring = false).performClick()
            waitFor(hasTestTag("tile-Фото 00000.jpg"))
            compose.onNodeWithContentDescription("Представление файлов").performClick()
            compose.onNodeWithText("Плитки в 2 столбца").assertIsSelected()
            compose.onNodeWithText("Плитки в 2 столбца").performClick()
        }
    }
}
