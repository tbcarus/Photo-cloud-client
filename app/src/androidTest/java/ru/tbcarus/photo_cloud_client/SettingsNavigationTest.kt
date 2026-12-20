package ru.tbcarus.photo_cloud_client

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import java.io.File

@RunWith(AndroidJUnit4::class)
class SettingsNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun section(index: Int) {
        compose.onNodeWithTag("settings-section-$index").performScrollTo().performClick()
        compose.waitForIdle()
    }
    private fun screenshot(name: String) {
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText("Получение", substring = true) or hasText("Получаем состояние", substring = true))
                .fetchSemanticsNodes().isEmpty()
        }
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(400) // SurfaceFlinger должен представить кадр после обновления Compose.
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val directory = File(context.getExternalFilesDir(null), "ui06-screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
    @Test fun settingsPauseNavigationAndAppearance() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("isolatedUi06") == "true")
        val port = requireNotNull(args.getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        val preferences = ServerPreferences(context)
        runBlocking { preferences.saveConnection("10.0.2.2", port) }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            waitFor(hasText("Email"))
            compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
            compose.onNodeWithText("Password").performTextInput("test-password")
            compose.onNodeWithText("Login").performClick()
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithText("Настройки").performClick()
            waitFor(hasTestTag("settings-section-0"))
            (0..5).forEach { compose.onNodeWithTag("settings-content-$it").assertDoesNotExist() }
            screenshot("01-settings")
            compose.ui07Screenshot("settings-root")
            section(0)
            screenshot("02-account")
            compose.onNodeWithText("Выйти").performClick()
            compose.onNodeWithText("Выйти из аккаунта?").assertExists()
            compose.onNodeWithText("Отмена").performClick()
            section(1)
            compose.onNodeWithTag("settings-content-0").assertDoesNotExist()
            screenshot("03-server")
            section(2)
            screenshot("04-backup")
            compose.onNode(isToggleable()).performClick()
            waitFor(hasText("Резервное копирование приостановлено"))
            compose.waitUntil(10_000) { runBlocking { preferences.backupPaused().first() } }
            screenshot("05-backup-paused")
            compose.ui07Screenshot("settings-backup-paused")
            activity.recreate()
            waitFor(hasTestTag("settings-content-2"))
            compose.onNode(isToggleable()).assertIsOn()
            compose.onNodeWithText("Камера").performScrollTo().performClick()
            waitFor(hasTestTag("camera-list"))
            compose.onNodeWithText("Резервное копирование приостановлено").assertExists()
            screenshot("11-camera-paused")
            compose.onNodeWithContentDescription("Назад").performClick()
            waitFor(hasTestTag("settings-content-2"))
            compose.onNodeWithText("Подключённые папки").performScrollTo().performClick()
            waitFor(hasTestTag("folder-list"))
            compose.onNodeWithText("Резервное копирование приостановлено").assertExists()
            screenshot("12-folders-paused")
            compose.onNodeWithContentDescription("Назад").performClick()
            section(3)
            screenshot("06-permissions")
            compose.ui07Screenshot("settings-permissions")
            section(4)
            screenshot("07-appearance")
            compose.onAllNodesWithText("Плитки в 3 столбца")[0].performScrollTo().performClick()
            compose.onNodeWithText("Список").performClick()
            compose.waitUntil(10_000) { runBlocking { preferences.libraryViewMode().first() == LibraryViewMode.LIST } }
            section(5)
            screenshot("08-about")
            compose.onNodeWithText("Файлы").performClick()
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithText("Резервное копирование приостановлено").assertExists()
            screenshot("09-files-paused")
            compose.ui07Screenshot("files-root")
            compose.onNodeWithContentDescription("Представление файлов").performClick()
            compose.onNodeWithText("Плитки в 2 столбца").performClick()
            compose.waitUntil(10_000) { runBlocking { preferences.libraryViewMode().first() == LibraryViewMode.TILES_2 } }
            compose.onNodeWithText("Настройки").performClick()
            section(4)
            compose.onNodeWithText("Плитки в 2 столбца").assertExists()
            compose.onNodeWithText("Активность").performClick()
            waitFor(hasTestTag("activity-Камера"))
            compose.onNodeWithText("Резервное копирование приостановлено").assertExists()
            screenshot("10-activity-paused")
            compose.ui07Screenshot("activity-paused")
            // Состояние оставлено для отдельной проверки после остановки процесса.
        }
    }

    @Test fun pauseSurvivesProcessRestart() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi06") == "true")
        assertTrue(runBlocking { ServerPreferences(context).backupPaused().first() })
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithText("Резервное копирование приостановлено").assertExists()
            screenshot("09-files-paused")
            compose.onNodeWithContentDescription("Добавить").performClick()
            compose.onNodeWithText("Загрузить файлы").assertIsEnabled()
            compose.onNodeWithText("Загрузить папку").assertIsEnabled()
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithText("Активность").performClick()
            waitFor(hasText("Резервное копирование приостановлено"))
            screenshot("10-activity-paused")
            compose.onNodeWithTag("activity-Камера").performClick()
            waitFor(hasText("Резервное копирование приостановлено"))
            screenshot("11-camera-paused")
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithTag("activity-Подключённые папки").performClick()
            waitFor(hasText("Резервное копирование приостановлено"))
            screenshot("12-folders-paused")
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithText("Настройки").performClick()
            section(2)
            compose.onNode(isToggleable()).assertIsOn()
            compose.onNode(isToggleable()).performClick()
            compose.waitUntil(10_000) { !runBlocking { ServerPreferences(context).backupPaused().first() } }
        }
    }
    @Test fun permissionsRefreshOnReturnAndLargeFontKeepsLowerSectionReachable() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi06") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithText("Настройки").performClick()
            section(3)
            activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            listOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.ACCESS_MEDIA_LOCATION).forEach { automation.grantRuntimePermission(context.packageName, it) }
            activity.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitFor(hasText("Полный доступ"))
            compose.onAllNodesWithText("Полный доступ").assertCountEquals(3)
            compose.onNodeWithText("Геоданные").performScrollTo().assertIsDisplayed()
            section(5)
            compose.onNodeWithText("Номер сборки ${BuildConfig.VERSION_CODE}").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun savedSessionOpensFilesAndActivityWithoutNetwork() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi06") == "true")
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("В облаке"))
            compose.onNodeWithText("Файлы").assertExists()
            compose.onNodeWithText("Активность").performClick()
            waitFor(hasTestTag("activity-Камера"))
            compose.onNodeWithTag("activity-Подключённые папки").assertExists()
        }
    }

}
