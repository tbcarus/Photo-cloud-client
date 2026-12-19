package ru.tbcarus.photo_cloud_client

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.*
import ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems
import ru.tbcarus.photo_cloud_client.ui.screens.activity.*
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesUiState
import ru.tbcarus.photo_cloud_client.ui.screens.library.FilesColorScheme
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupUiState
import ru.tbcarus.photo_cloud_client.utils.Routes
import java.io.File

/** Снимки production-компонента на тестовых состояниях; запуск только на отдельном пустом AVD. */
@RunWith(AndroidJUnit4::class)
class ActivityAppearanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun activityScenarios() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi05a") == "true")
        val camera = mutableStateOf(FilesUiState(cameraCheckLoaded = true,
            backupState = BackupState(BackupPhase.SYNCED, emptyList(), false, MediaFileCounters(), 1, null)))
        val folders = mutableStateOf(FolderBackupUiState(account = BackupAccount("http://fixture.invalid/", "test"), loaded = true))
        val jobs = mutableStateOf(emptyList<ManualUploadJob>())
        var opened = ""
        compose.setContent {
            MaterialTheme(colorScheme = FilesColorScheme) {
                Scaffold(topBar = { TopAppBar(title = { Text("Активность") }) }, bottomBar = {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        bottomNavItems.forEach { item -> NavigationBarItem(selected = item.route == Routes.Files,
                            onClick = {}, icon = { Icon(item.icon, null) }, label = { Text(item.label) }) }
                    }
                }) { padding ->
                    androidx.compose.foundation.layout.Box(Modifier.padding(padding)) {
                        ActivityContent(cameraSummary(camera.value), foldersSummary(folders.value),
                            transfersSummary(jobs.value, TransferState.Idle),
                            { opened = "camera" }, { opened = "folders" }, { opened = "transfers" })
                    }
                }
            }
        }
        compose.onNodeWithTag("activity-warnings").assertDoesNotExist()
        listOf("Камера", "Папки", "Передачи").forEach { compose.onNodeWithTag("activity-$it").assertIsDisplayed() }
        screenshot("01-normal")
        val source = BackupSource(1, "fixture", "content://fixture", "Pictures", "Pictures", 1,
            "http://fixture.invalid/", "test", RegistrationState.ACTIVE, null, SourceAccess.AVAILABLE, 1)
        compose.runOnIdle {
            camera.value = camera.value.copy(backupState = camera.value.backupState!!.copy(
                phase = BackupPhase.RUNNING, isRunning = true, counters = MediaFileCounters(toUpload = 24)))
            folders.value = folders.value.copy(sources = listOf(source))
            jobs.value = listOf(ManualUploadJob.RUNNING, ManualUploadJob.QUEUED, ManualUploadJob.QUEUED).mapIndexed { i, status ->
                ManualUploadJob("$i", "http://fixture.invalid/", "test", "content://fixture/$i", "$i.jpg", 1,
                    "image/jpeg", null, 1, false, status = status, operationId = "appearance-$i")
            }
        }
        compose.onNodeWithText("В обработке: 1 · Ожидают: 2").assertIsDisplayed()
        screenshot("02-active")
        compose.runOnIdle {
            camera.value = camera.value.copy(backupState = camera.value.backupState!!.copy(phase = BackupPhase.WAITING, isRunning = false))
            folders.value = folders.value.copy(sources = listOf(source.copy(accessState = SourceAccess.PERMISSION_LOST)))
            jobs.value = listOf(jobs.value.first().copy(status = ManualUploadJob.FAILED))
        }
        compose.onNodeWithText("Папки: требуется восстановить доступ").performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals("folders", opened) }
        screenshot("03-attention")
        compose.runOnIdle {
            folders.value = folders.value.copy(sources = listOf(source))
            jobs.value = emptyList()
            camera.value = camera.value.copy(cameraCheck = CameraCheckView(CameraCheck(runId = "fixture",
                state = CameraCheckState.AWAITING_DECISION, stage = CameraCheckStage.DONE,
                serverUrl = "http://fixture.invalid/", accountId = "test", startedAt = 1, deferred = true), CameraCheckCounts(missing = 24)))
        }
        compose.onNodeWithText("Камера на паузе: требуется решение по проверке копий").performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals("camera", opened) }
        screenshot("04-q01-decision")
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "ui05a").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try { File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
}
