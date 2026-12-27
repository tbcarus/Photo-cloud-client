package ru.tbcarus.photo_cloud_client

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.ui.screens.library.DeleteDialog
import ru.tbcarus.photo_cloud_client.ui.screens.library.Deletion
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryItem
import java.io.File

@RunWith(AndroidJUnit4::class)
class LibraryDeleteDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun unknownResultOffersReadingWithoutAnotherDelete() {
        require(InstrumentationRegistry.getArguments().getString("isolatedP02") == "true")
        var deletion by mutableStateOf(Deletion(1,
            LibraryItem.File(FileItemDto(id = 10, originalFilename = "Фотография.jpg")),
            FolderDto(1, null, "root", "ROOT")))
        var deletes = 0
        var refreshes = 0
        compose.setContent {
            MaterialTheme {
                DeleteDialog(deletion,
                    onConfirm = {
                        deletes++
                        deletion = deletion.copy(unknownResult = true,
                            error = "Результат удаления неизвестен. Обновите каталог. Завершение удаления на сервере может занять время.")
                    },
                    onRefresh = { refreshes++ }, onDismiss = { refreshes++ })
            }
        }
        compose.onNodeWithText("Удалить", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Результат удаления неизвестен", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Удалить", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Обновить").assertIsDisplayed()
        compose.onNodeWithText("Отмена").assertDoesNotExist()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.getExternalFilesDir(null), "p02-screenshots").apply { mkdirs() }
        val image = compose.onNode(isDialog()).captureToImage().asAndroidBitmap()
        File(directory, "delete-unknown.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        compose.onNodeWithText("Обновить").performClick()
        compose.runOnIdle {
            assertEquals(1, deletes)
            assertEquals(1, refreshes)
        }
    }
}
