package ru.tbcarus.photo_cloud_client.ui.screens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.ui.screens.library.ComposeTestSetup

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SettingsSectionsTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeTestSetup()).around(compose)
    @Test fun oneExpandedSectionSurvivesRecreationAndLowerContentIsVisible() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                SettingsSections(List(6) { "Дополнительная строка" }) { Text("Содержимое $it") }
            }
        }
        (0..5).forEach { compose.onNodeWithTag("settings-content-$it").assertDoesNotExist() }
        compose.onNodeWithTag("settings-section-0").performClick()
        compose.onNodeWithText("Содержимое 0").assertIsDisplayed()
        compose.onNodeWithTag("settings-section-5").performScrollTo().performClick()
        compose.onNodeWithText("Содержимое 0").assertDoesNotExist()
        compose.onNodeWithText("Содержимое 5").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Содержимое 5").assertIsDisplayed()
        compose.onNodeWithTag("settings-section-5").performClick()
        compose.onNodeWithText("Содержимое 5").assertDoesNotExist()
    }
}
