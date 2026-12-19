package ru.tbcarus.photo_cloud_client

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.transfer.*
import ru.tbcarus.photo_cloud_client.ui.screens.activity.TransfersScreen
import ru.tbcarus.photo_cloud_client.ui.screens.library.FilesColorScheme
import java.io.File

@RunWith(AndroidJUnit4::class)
class TransfersDownloadAppearanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun downloadStates() {
        require(InstrumentationRegistry.getArguments().getString("isolatedUi05d3") == "true")
        val state = mutableStateOf<TransferState>(TransferState.Running(1, TransferKind.DOWNLOAD, 1, 1, "Отчёт.pdf", 512, 1024))
        compose.setContent {
            MaterialTheme(colorScheme = FilesColorScheme) {
                Scaffold(topBar = { TopAppBar(title = { Text("Передачи") }, navigationIcon = {
                    IconButton(onClick = {}) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                }, colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)) }, bottomBar = {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems.forEach { item ->
                            NavigationBarItem(selected = item.route == ru.tbcarus.photo_cloud_client.utils.Routes.Files,
                                onClick = {}, icon = { Icon(item.icon, null) }, label = { Text(item.label, fontSize = 10.sp) })
                        }
                    }
                }) { padding ->
                    Box(Modifier.padding(padding)) {
                        TransfersScreen(transferOperations(emptyList(), emptyList(), state.value, BackupAccount("fixture", "test")), {}, {})
                    }
                }
            }
        }
        compose.onNodeWithText("Скачивание и проверка файла").assertExists()
        screenshot("07a-download")
        compose.runOnIdle { state.value = TransferState.AwaitingDestination(1, "Отчёт.pdf") }
        compose.onNodeWithText("Выберите место сохранения").assertExists()
        screenshot("07b-awaiting-destination")
        compose.runOnIdle { state.value = TransferState.Running(1, TransferKind.DOWNLOAD, 1, 1, "Отчёт.pdf", 512, 1024, saving = true) }
        compose.onNodeWithText("Сохранение файла").assertExists()
    }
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
}
