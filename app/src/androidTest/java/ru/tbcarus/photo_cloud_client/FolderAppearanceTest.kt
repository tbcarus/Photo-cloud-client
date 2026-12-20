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
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems
import ru.tbcarus.photo_cloud_client.ui.screens.library.FilesColorScheme
import ru.tbcarus.photo_cloud_client.ui.screens.settings.*
import ru.tbcarus.photo_cloud_client.utils.Routes
import java.io.File

@RunWith(AndroidJUnit4::class)
class FolderAppearanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val account = BackupAccount("http://fixture.invalid/", "test")
    private fun source(id: Long, name: String) = BackupSource(id, "fixture-$id",
        "content://com.android.externalstorage.documents/tree/primary%3A$name", name, name, id + 100,
        account.serverUrl, account.accountId, RegistrationState.ACTIVE, null, SourceAccess.AVAILABLE, 1, lastScanAt = 1797256800000)
    private fun file(status: BackupFileStatus) = BackupFile(1, 1, 1, "Отчёт.pdf", "Отчёт.pdf", "hidden", "application/pdf",
        100, null, null, null, null, status, "Файл не читается; повтор при следующем обходе",
        lastFailureAt = null, seenGeneration = 1, missingSince = null)

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun folderScenarios() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi05c") == "true")
        var state by mutableStateOf(FolderBackupUiState(account = account, loaded = true))
        var selected by mutableStateOf<Long?>(null)
        var adds = 0
        var opens = 0
        var restores = 0
        var disables = 0
        compose.setContent {
            MaterialTheme(colorScheme = FilesColorScheme) {
                Scaffold(topBar = { TopAppBar(title = { Text(if (selected == null) "Подключённые папки" else state.sources.firstOrNull { it.id == selected }?.localName ?: "Папка") },
                    navigationIcon = { IconButton(onClick = { selected = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }) },
                    bottomBar = { NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        bottomNavItems.forEach { item ->
                            val active = item.route == Routes.Files
                            NavigationBarItem(selected = active, onClick = {},
                                icon = { Icon(item.icon, null) },
                                label = { Text(item.label, fontWeight = if (active) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = androidx.compose.ui.graphics.Color.White,
                                    selectedTextColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudBlueDark,
                                    indicatorColor = MaterialTheme.colorScheme.primary,
                                    unselectedIconColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudGraphite,
                                    unselectedTextColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudGraphite))
                        }
                    } }) { padding -> Box(Modifier.padding(padding)) {
                    key(selected) {
                        if (selected == null) FolderListContent(state, { adds++ }, { selected = it })
                        else FolderDetailContent(state, selected!!, onCloud = { opens++ }, onRestore = { restores++ }, onDisable = { disables++ })
                    }
                } }
            }
        }
        compose.onNodeWithText("Нет подключённых папок").assertIsDisplayed()
        screenshot("01-empty")
        compose.onNodeWithText("Добавить папку").performClick()
        compose.runOnIdle {
            assertEquals(1, adds)
            state = state.copy(sources = listOf(source(1, "Документы"), source(2, "Telegram"),
                source(3, "Pictures").copy(accessState = SourceAccess.PERMISSION_LOST)),
                counters = mapOf(1L to SourceFileCounters(1, 1, 0, 0, 0, 0), 2L to SourceFileCounters(2, 0, 12, 0, 0, 0)),
                detailSourceId = 1, detailFiles = listOf(file(BackupFileStatus.SYNCED)))
        }
        compose.onNodeWithText("Ожидают обработки и загрузки: 12 файлов").assertIsDisplayed()
        val problemTop = compose.onNodeWithTag("folder-3").fetchSemanticsNode().boundsInRoot.top
        assertTrue(problemTop < compose.onNodeWithTag("folder-1").fetchSemanticsNode().boundsInRoot.top)
        screenshot("02-list")
        compose.onNodeWithTag("folder-1").performClick()
        compose.onNodeWithText("Обнаружено: 1").assertIsDisplayed()
        compose.onNodeWithText("Сохранено: 1").assertIsDisplayed()
        compose.ui07Screenshot("folder-statistics")
        compose.onNodeWithText("Отчёт.pdf").assertDoesNotExist()
        compose.onNodeWithText("Открыть в облаке").performClick()
        compose.runOnIdle { assertEquals(1, opens) }
        screenshot("03-normal")
        compose.onNodeWithText("Отключить резервное копирование").performScrollTo().performClick()
        compose.onNodeWithText("Файлы на телефоне и в облаке сохранятся", substring = true).assertIsDisplayed()
        screenshot("05-disable")
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle { assertEquals(0, disables) }
        compose.onNodeWithText("Отключить резервное копирование").performClick()
        compose.onNodeWithText("Отключить", useUnmergedTree = true).performClick()
        compose.runOnIdle {
            assertEquals(1, disables)
            state = state.copy(sources = state.sources.map { if (it.id == 1L) it.copy(accessState = SourceAccess.PERMISSION_LOST) else it },
                counters = state.counters + (1L to SourceFileCounters(1, 0, 0, 0, 1, 0)), detailFiles = listOf(file(BackupFileStatus.FAILED)))
        }
        compose.onNodeWithTag("folder-details").performScrollToIndex(0)
        compose.onNodeWithText("Восстановить доступ").performClick()
        compose.runOnIdle { assertEquals(1, restores) }
        screenshot("04-problem")
        compose.onNodeWithText("Отчёт.pdf").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithTag("folder-list").assertExists()
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "ui05c").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try { File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
}
