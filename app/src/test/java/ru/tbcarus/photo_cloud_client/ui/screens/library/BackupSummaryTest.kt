package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.media.BackupPhase
import ru.tbcarus.photo_cloud_client.media.BackupState
import ru.tbcarus.photo_cloud_client.media.MediaFileCounters

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackupSummaryTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeTestSetup()).around(compose)

    @Test fun summaryUpdatesFromStateAndOpensActivity() {
        val state = mutableStateOf<BackupState?>(null)
        var opens = 0
        compose.setContent { MaterialTheme(colorScheme = FilesColorScheme) { BackupSummary(state.value) { opens++ } } }
        compose.onNodeWithText("Получаем состояние…").assertExists()
        val expected = mapOf(
            BackupPhase.RUNNING to "Выполняется резервное копирование",
            BackupPhase.WAITING to "Ожидает проверки фотографий",
            BackupPhase.ATTENTION_REQUIRED to "Требуется внимание",
            BackupPhase.SYNCED to "Все обнаруженные фото сохранены"
        )
        expected.forEach { (phase, title) ->
            compose.runOnIdle { state.value = BackupState(phase, emptyList(), phase == BackupPhase.RUNNING, MediaFileCounters(), null, null) }
            compose.onNodeWithText(title).assertExists()
            compose.onNodeWithTag("backup-summary").performClick()
        }
        assertEquals(4, opens)
    }
}
