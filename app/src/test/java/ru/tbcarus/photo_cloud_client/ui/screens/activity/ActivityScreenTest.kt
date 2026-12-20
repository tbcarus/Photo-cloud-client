package ru.tbcarus.photo_cloud_client.ui.screens.activity

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.ui.screens.library.ComposeTestSetup

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ActivityScreenTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeTestSetup()).around(compose)

    @Test fun threeSectionsUpdateAndWarningsOpenTheirDetails() {
        val camera = mutableStateOf(ActivitySummary("Ожидание проверки фото и видео"))
        var target = ""
        compose.setContent {
            MaterialTheme {
                ActivityContent(camera.value, ActivitySummary("Нет подключённых папок"), ActivitySummary("Нет текущих передач"),
                    { target = "camera" }, { target = "folders" }, { target = "transfers" })
            }
        }
        compose.onNodeWithTag("activity-warnings").assertDoesNotExist()
        listOf("Камера" to "camera", "Подключённые папки" to "folders", "Передачи" to "transfers").forEach { (title, route) ->
            compose.onNodeWithTag("activity-$title").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(route, target) }
        }
        compose.runOnIdle { camera.value = ActivitySummary("На паузе", "Требуется решение Q-01") }
        compose.onNodeWithText("На паузе").assertDoesNotExist()
        compose.onNodeWithText("Требуется решение Q-01").performClick()
        compose.runOnIdle { assertEquals("camera", target); camera.value = ActivitySummary("Все сохранено") }
        compose.onNodeWithTag("activity-warnings").assertDoesNotExist()
        compose.onNodeWithText("Все сохранено").assertIsDisplayed()
    }

    @Test fun transferAttentionUsesRussianPluralForms() {
        val attention = mutableStateOf(1)
        compose.setContent {
            MaterialTheme {
                ActivityContent(ActivitySummary("Камера"), ActivitySummary("Папки"),
                    ActivitySummary("Передачи", "Требуют внимания", attention.value), {}, {}, {})
            }
        }
        listOf(1 to "Требует внимания 1 передача", 2 to "Требуют внимания 2 передачи",
            5 to "Требуют внимания 5 передач").forEach { (count, label) ->
            compose.runOnIdle { attention.value = count }
            compose.onNodeWithText(label).assertExists()
        }
    }
}
