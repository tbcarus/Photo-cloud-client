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
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadJob

/** Настоящие маршруты и подписки Room; только пустой AVD и локальный fixture-сервер. */
@RunWith(AndroidJUnit4::class)
class ActivityNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun routesAndRoomUpdates() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("isolatedUi05a") == "true")
        val port = requireNotNull(args.getString("fixturePort"))
        require(port.toInt() in 1024..65535 && port != "8080")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val url = "http://10.0.2.2:$port/"
        runBlocking { ServerPreferences(context).saveConnection("10.0.2.2", port) }
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("Email"))
            compose.onNodeWithText("Email").performTextInput("ui03a@example.test")
            compose.onNodeWithText("Password").performTextInput("test-password")
            compose.onNodeWithText("Login").performClick()
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithTag("backup-summary").performClick()
            waitFor(hasTestTag("activity-Камера"))
            compose.onNodeWithText("Нет подключённых папок").assertExists()
            compose.onNodeWithText("Нет текущих передач").assertExists()
            for ((title, detail) in listOf("Камера" to "Проверить копии", "Подключённые папки" to "Добавить папку", "Передачи" to "Нет передач")) {
                compose.onNodeWithTag("activity-$title").performClick()
                waitFor(hasText(detail))
                if (title == "Камера") {
                    compose.onNodeWithText("Все файлы").performScrollTo().performClick()
                    waitFor(hasText("Локальные записи камеры и состояния резервного копирования"))
                    compose.onNodeWithContentDescription("Назад").performClick()
                    waitFor(hasText("Проверка резервных копий"))
                }
                compose.onNodeWithContentDescription("Назад").performClick()
                waitFor(hasTestTag("activity-Камера"))
            }
            val db = AppDatabase.getInstance(context)
            runBlocking {
                db.cameraCheckDao().put(CameraCheck(runId = "ui05a", state = CameraCheckState.AWAITING_DECISION,
                    stage = CameraCheckStage.DONE, serverUrl = url, accountId = "ui03a@example.test",
                    startedAt = 1, deferred = true, missing = 2))
                db.backupSourceDao().insert(BackupSource(sourceUuid = "ui05a", treeUri = "content://fixture/tree/missing",
                    localName = "Test", serverName = "Test", serverRootFolderId = 10, serverUrl = url,
                    accountId = "ui03a@example.test", registrationState = RegistrationState.ACTIVE,
                    registrationError = null, accessState = SourceAccess.PERMISSION_LOST, createdAt = 1))
                db.manualUploadDao().insert(listOf(ManualUploadJob("ui05a", url, "ui03a@example.test",
                    "content://fixture/file", "Test.jpg", 1, "image/jpeg", null, 1, false,
                    status = ManualUploadJob.FAILED, error = "Нет доступа к файлу", operationId = "ui05a")))
                ServerPreferences(context).saveBackupPaused(true)
            }
            waitFor(hasText("Резервное копирование приостановлено"))
            waitFor(hasText("требуется решение по проверке копий"))
            waitFor(hasText("требуется восстановить доступ"))
            waitFor(hasText("требуют внимания: 1"))
            compose.ui07Screenshot("activity-pause-error")
            compose.onNodeWithText("требуется решение по проверке копий").performClick()
            waitFor(hasText("Показать результат"))
            compose.onNodeWithText("Отказаться от проверки").assertExists()
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithTag("activity-Передачи").performClick()
            waitFor(hasText("Test.jpg"))
            compose.onNodeWithText("Test.jpg").performClick()
            waitFor(hasContentDescription("Действия с файлом"))
            compose.onNodeWithContentDescription("Действия с файлом").performClick()
            waitFor(hasText("Повторить"))
            compose.onNodeWithText("Удалить запись").performClick()
            compose.onNodeWithContentDescription("Назад").performClick()
            waitFor(hasText("Нет передач"))
            compose.onNodeWithContentDescription("Назад").performClick()
            waitFor(hasText("Нет текущих передач"))
            compose.onNodeWithText("требуется восстановить доступ").performClick()
            waitFor(hasTestTag("folder-list"))
            compose.onNodeWithText("Test").performClick()
            waitFor(hasText("Отключить резервное копирование"))
            waitFor(hasText("Восстановить доступ"))
            compose.onNodeWithContentDescription("Назад").performClick()
            waitFor(hasTestTag("folder-list"))
            compose.onNodeWithContentDescription("Назад").performClick()
            waitFor(hasTestTag("activity-Подключённые папки"))
            compose.onNodeWithText("Файлы").performClick()
            waitFor(hasTestTag("backup-summary"))
            compose.onNodeWithTag("backup-summary").performClick()
            waitFor(hasTestTag("activity-Камера"))
        }
    }
}
