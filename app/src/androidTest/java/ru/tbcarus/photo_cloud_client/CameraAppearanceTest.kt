package ru.tbcarus.photo_cloud_client

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems
import ru.tbcarus.photo_cloud_client.ui.screens.CameraContent
import ru.tbcarus.photo_cloud_client.ui.screens.files.*
import ru.tbcarus.photo_cloud_client.ui.screens.library.FilesColorScheme
import ru.tbcarus.photo_cloud_client.utils.Routes
import java.io.File

/** Production UI на фиксированных состояниях без сервера; только отдельный пустой AVD. */
@RunWith(AndroidJUnit4::class)
class CameraAppearanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun file(id: Long, status: MediaFileStatus) = MediaFile(id, uri = "content://fixture/$id",
        displayName = if (id == 3L) "VID_20261214_120300.mp4" else "IMG_20261214_12000$id.jpg",
        relativePath = "DCIM/Camera/", mimeType = "image/jpeg", size = 2345678,
        createdAt = id, lastModified = id, checksum = "test", status = status,
        failureReason = if (status == MediaFileStatus.FAILED) FailureReason.PERMISSION else null)

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun cameraScenarios() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi05b") == "true")
        val normal = FilesUiState(files = listOf(file(1, MediaFileStatus.SYNCED)), filesLoaded = true,
            cameraCheckLoaded = true, backupState = BackupState(BackupPhase.SYNCED, emptyList(), false,
                MediaFileCounters(total = 1, synced = 1), 1, null))
        var state by mutableStateOf(normal)
        var all by mutableStateOf(false)
        var retries = 0
        var starts = 0
        var confirms = 0
        compose.setContent {
            MaterialTheme(colorScheme = FilesColorScheme) {
                Scaffold(topBar = { TopAppBar(title = { Text(if (all) "Все файлы" else "Камера") },
                    navigationIcon = { IconButton(onClick = { all = false }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }) },
                    bottomBar = { NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        bottomNavItems.forEach { item ->
                            val selected = item.route == Routes.Files
                            NavigationBarItem(selected = selected, onClick = {},
                                icon = { Icon(item.icon, null) },
                                label = { Text(item.label, fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal,
                                    fontSize = if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f) 10.sp else 12.sp,
                                    maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = androidx.compose.ui.graphics.Color.White,
                                    selectedTextColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudBlueDark,
                                    indicatorColor = MaterialTheme.colorScheme.primary,
                                    unselectedIconColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudGraphite,
                                    unselectedTextColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudGraphite))
                        }
                    } }) { padding -> Box(Modifier.padding(padding)) {
                        key(all) { CameraContent(state, onAllFiles = { all = true }, onRetry = { retries++ },
                            checkActions = CameraCheckActions(onStart = { starts++ }, onConfirm = { confirms++ },
                                onDefer = { state = state.copy(cameraCheck = state.cameraCheck!!.let { it.copy(check = it.check.copy(deferred = true)) }) }),
                            allFiles = all) }
                    } }
            }
        }
        compose.onNodeWithText("Все обнаруженные фото и видео сохранены").assertIsDisplayed()
        compose.onNodeWithText("IMG_20261214_120001.jpg").assertDoesNotExist()
        screenshot("01-normal")
        compose.onNodeWithText("Проверить копии").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, starts) }
        compose.runOnIdle {
            state = normal.copy(files = listOf(file(1, MediaFileStatus.SYNCED), file(2, MediaFileStatus.FAILED),
                file(3, MediaFileStatus.UPLOADING), file(4, MediaFileStatus.PENDING)),
                backupState = normal.backupState!!.copy(phase = BackupPhase.RUNNING, isRunning = true,
                    counters = MediaFileCounters(total = 4, synced = 1, failed = 1, preparing = 1, toUpload = 1)))
        }
        compose.onNodeWithText("Обнаружено: 4").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Сохранено: 1").assertExists()
        compose.onNodeWithText("Ожидают: 1").assertExists()
        compose.onNodeWithText("В обработке: 1").assertExists()
        compose.onNodeWithTag("camera-list").performScrollToIndex(2)
        compose.ui07Screenshot("camera-statistics")
        compose.onNodeWithTag("camera-list").performScrollToIndex(3)
        compose.onNodeWithText("Повторить загрузку").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
        compose.onNodeWithTag("camera-list").performScrollToIndex(6)
        compose.onNodeWithText("IMG_20261214_120002.jpg").assertIsDisplayed()
        screenshot("02-current-problems")
        compose.onNodeWithTag("camera-list").performScrollToIndex(5)
        compose.onNodeWithText("Все файлы").performClick()
        compose.onNodeWithText("IMG_20261214_120001.jpg").assertIsDisplayed()
        screenshot("03-all-files")
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("IMG_20261214_120001.jpg").assertDoesNotExist()
        compose.runOnIdle {
            state = normal.copy(cameraCheck = CameraCheckView(CameraCheck(runId = "fixture",
                state = CameraCheckState.RUNNING, stage = CameraCheckStage.HASH,
                serverUrl = "http://fixture.invalid/", accountId = "test", startedAt = 1),
                CameraCheckCounts(total = 12, prepared = 4)))
        }
        compose.onNodeWithTag("camera-list").performScrollToIndex(1)
        compose.onNodeWithText("Выполняется проверка резервных копий").assertIsDisplayed()
        compose.onNodeWithTag("camera-list").performScrollToIndex(3)
        compose.onNodeWithText("Шаг 2 из 4: Вычисление checksum — 4 / 12 (33%)").performScrollTo().assertIsDisplayed()
        screenshot("04-check-running")
        compose.runOnIdle {
            state = state.copy(cameraCheck = state.cameraCheck!!.let { it.copy(
                check = it.check.copy(state = CameraCheckState.AWAITING_DECISION, stage = CameraCheckStage.DONE),
                counts = CameraCheckCounts(total = 12, confirmed = 9, missing = 3)) })
        }
        compose.onNodeWithTag("camera-list").performScrollToIndex(3)
        compose.onNodeWithText("Не найдено на сервере: 3").performScrollTo().assertIsDisplayed()
        screenshot("05-check-decision")
        compose.onNodeWithText("Позже").performClick()
        compose.onNodeWithText("Автоматическая загрузка камеры приостановлена: 3 файла ждут решения.").assertIsDisplayed()
        screenshot("06-check-deferred")
        compose.onNodeWithText("Загрузить 3 файла").performClick()
        compose.runOnIdle { assertEquals(1, confirms) }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        // SurfaceFlinger должен представить кадр после готовности дерева Compose.
        Thread.sleep(500)
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "ui05b").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try { File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
}
