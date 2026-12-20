package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PhoneAppearanceTest {
    @Test fun folderModesPersistIndependentlyOfCloud() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val preferences = ServerPreferences(context)
        assertEquals(LibraryViewMode.TILES_3, preferences.phoneFolderViewMode().first())
        preferences.saveLibraryViewMode(LibraryViewMode.GALLERY)
        for (mode in listOf(LibraryViewMode.LIST, LibraryViewMode.TILES_2, LibraryViewMode.TILES_3)) {
            preferences.savePhoneFolderViewMode(mode)
            assertEquals(mode, ServerPreferences(context).phoneFolderViewMode().first())
            assertEquals(LibraryViewMode.GALLERY, preferences.libraryViewMode().first())
        }
        try { preferences.savePhoneFolderViewMode(LibraryViewMode.GALLERY); fail("Gallery is not a folder mode") }
        catch (_: IllegalArgumentException) { }
        assertEquals(LibraryViewMode.TILES_3, preferences.phoneFolderViewMode().first())
    }

    @Test fun duplicateNamesKeepPathsAndOnlyAmbiguousPathsShowVolumes() {
        val a = "external_primary/DCIM/UI04/"
        val b = "external_primary/Pictures/UI04/"
        val c = "abcd-1234/DCIM/UI04/"
        assertEquals("UI04", phoneFolderName(a, listOf("external_primary")))
        assertEquals("DCIM/UI04", phoneFolderPath(a, listOf(a, b)))
        assertEquals("Pictures/UI04", phoneFolderPath(b, listOf(a, b)))
        assertEquals("Внутренняя память • DCIM/UI04", phoneFolderPath(a, listOf(a, b, c)))
        assertEquals("Внешняя память • DCIM/UI04", phoneFolderPath(c, listOf(a, b, c)))
        assertEquals("DCIM/UI04", phoneFolderShortPath(a, listOf(a, b)))
        assertEquals("Pictures/UI04", phoneFolderShortPath(b, listOf(a, b)))
        assertEquals("Внутренняя память • DCIM/UI04", phoneFolderShortPath(a, listOf(a, b, c)))
        assertEquals("Внешняя память • DCIM/UI04", phoneFolderShortPath(c, listOf(a, b, c)))
        val long = "external_primary/Pictures/Travel/2026/Camera/"
        assertEquals("…/Camera", phoneFolderShortPath(long, listOf(long)))
        assertEquals("Внутренняя память", phoneFolderName("external_primary/", emptyList()))
        assertEquals("Внутренняя память", phoneFolderPath("external_primary", listOf("external_primary")))
        assertNotEquals(phoneVolumeLabel("a", listOf("a", "b")), phoneVolumeLabel("b", listOf("a", "b")))
    }

    @Test fun fileCountsUseRussianPluralForms() {
        assertEquals(listOf("0 файлов", "1 файл", "2 файла", "3 файла", "5 файлов", "11 файлов", "12 файлов", "21 файл", "24 файла", "111 файлов"),
            listOf(0, 1, 2, 3, 5, 11, 12, 21, 24, 111).map(::phoneFileCount))
    }
}
