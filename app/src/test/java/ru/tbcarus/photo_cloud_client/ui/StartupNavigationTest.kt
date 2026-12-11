package ru.tbcarus.photo_cloud_client.ui

import org.junit.Assert.*
import org.junit.Test
import ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems
import ru.tbcarus.photo_cloud_client.utils.Routes

class StartupNavigationTest {
    @Test fun waitsForPreferencesWithoutShowingNetwork() {
        for (configured in listOf(false, true)) for (loggedIn in listOf(false, true)) {
            assertNull(startupDestination(false, configured, loggedIn))
        }
    }
    @Test fun firstRunGoesThroughServerThenLoginThenFiles() {
        assertEquals(Routes.Network, startupDestination(true, false, false))
        assertEquals(Routes.Login, startupDestination(true, true, false))
        assertEquals(Routes.Library, startupDestination(true, true, true))
    }
    @Test fun savedSessionNeedsNoConnectionProbeToOpenFiles() {
        assertEquals(Routes.Library, startupDestination(true, true, true))
        assertEquals(Routes.Network, startupDestination(true, false, true))
    }
    @Test fun threeTabsKeepExistingScreenRoutes() {
        assertEquals(listOf("Файлы", "Активность", "Настройки"), bottomNavItems.map { it.label })
        assertEquals(listOf(Routes.Library, Routes.Files, Routes.Settings), bottomNavItems.map { it.route })
    }
}
