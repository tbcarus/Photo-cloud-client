package ru.tbcarus.photo_cloud_client.ui.components

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.utils.Routes

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BottomNavItemsTest {

    @Test
    fun threeTabsKeepLibraryAndActivityRoutes() {
        assertEquals(
            listOf(Routes.Library, Routes.Files, Routes.Settings),
            bottomNavItems.map { it.route }
        )
        assertEquals(listOf("Файлы", "Активность", "Настройки"), bottomNavItems.map { it.label })
    }
}
