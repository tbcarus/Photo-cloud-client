package ru.tbcarus.photo_cloud_client.ui.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.ui.screens.library.ComposeTestSetup

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FileStatisticsTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeTestSetup()).around(compose)

    @Test fun narrowWidthKeepsLabelsAndNumbersTogetherWithoutDanglingDivider() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(280.dp)) {
                    FileStatistics(listOf(FileStatistic("Обнаружено", 1250), FileStatistic("Сохранено", 1190),
                        FileStatistic("Ошибки", 3, error = true)))
                }
            }
        }
        compose.onNodeWithText("Обнаружено: 1 250").assertExists()
        compose.onNodeWithText("Сохранено: 1 190").assertExists()
        compose.onNodeWithText("Ошибки: 3").assertExists()
        compose.onNodeWithText("│").assertDoesNotExist()
    }

    @Test fun largeFontAndCountsMoveWholePairToSeparateLines() {
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                    Box(Modifier.width(320.dp)) {
                        FileStatistics(listOf(FileStatistic("Обнаружено", 1_250_000), FileStatistic("Сохранено", 1_190_000)))
                    }
                }
            }
        }
        compose.onNodeWithText("Обнаружено: 1 250 000").assertExists()
        compose.onNodeWithText("Сохранено: 1 190 000").assertExists()
        compose.onNodeWithText("│").assertDoesNotExist()
    }
}
