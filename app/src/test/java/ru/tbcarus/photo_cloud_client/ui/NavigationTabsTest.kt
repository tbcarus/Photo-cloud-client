package ru.tbcarus.photo_cloud_client.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.ui.components.BottomNavigationBar
import ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems
import ru.tbcarus.photo_cloud_client.ui.components.navigateToTab
import ru.tbcarus.photo_cloud_client.ui.screens.library.ComposeTestSetup
import ru.tbcarus.photo_cloud_client.utils.Routes

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NavigationTabsTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeTestSetup()).around(compose)
    @Test fun activityDetailsReturnToSummaryAndTabDoesNotRestoreDetails() {
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = Routes.Library) {
                (listOf(Routes.Library, Routes.Files) + Routes.activityDetails).forEach { route ->
                    composable(route) { Text(route) }
                }
            }
        }
        compose.runOnIdle { nav.navigateToTab(Routes.Files) }
        for (route in Routes.activityDetails) {
            compose.runOnIdle { nav.navigate(route) }
            compose.runOnIdle {
                assertTrue(nav.popBackStack())
                assertEquals(Routes.Files, nav.currentDestination?.route)
                nav.navigate(route)
                nav.navigateToTab(Routes.Library)
                nav.navigateToTab(Routes.Files)
            }
            compose.runOnIdle { assertEquals(Routes.Files, nav.currentDestination?.route) }
        }
    }
    @Test fun switchingTabsDoesNotAccumulateBackStack() {
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            Column {
                NavHost(nav, startDestination = Routes.Library) {
                    listOf(Routes.Library, Routes.Files, Routes.Settings, Routes.Network, Routes.Login).forEach { route ->
                        composable(route) { Text("screen:$route") }
                    }
                }
                BottomNavigationBar(bottomNavItems, nav)
            }
        }
        repeat(3) {
            compose.onNodeWithText("Активность").performClick()
            compose.onNodeWithText("Настройки").performClick()
            compose.onNodeWithText("Файлы").performClick()
        }
        compose.runOnIdle { assertFalse(nav.popBackStack()) }
    }

    @Test fun backFromServerAndAccountReturnsToSettings() {
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = Routes.Library) {
                listOf(Routes.Library, Routes.Settings, Routes.Network, Routes.Login).forEach { route ->
                    composable(route) { Text(route) }
                }
            }
        }
        compose.runOnIdle { nav.navigate(Routes.Settings) }
        for (route in listOf(Routes.Network, Routes.Login)) {
            compose.runOnIdle { nav.navigate(route) }
            compose.runOnIdle {
                assertEquals(route, nav.currentDestination?.route)
                assertTrue(nav.popBackStack())
                assertEquals(Routes.Settings, nav.currentDestination?.route)
            }
        }
    }
}
