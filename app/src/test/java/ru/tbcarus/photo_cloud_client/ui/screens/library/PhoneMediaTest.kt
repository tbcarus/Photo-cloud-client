package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.transfer.LocalDocuments
import ru.tbcarus.photo_cloud_client.transfer.isMediaStoreUri

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PhoneMediaTest {
    @Test @Config(sdk = [29]) fun android10RequestsLegacyMediaPermission() {
        assertArrayEquals(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), phonePermissions())
    }

    @Test @Config(sdk = [34]) fun android14RequestsSeparateAndSelectedAccess() {
        assertArrayEquals(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO,
            android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED), phonePermissions())
    }

    @Test fun deniedVideoCollectionDoesNotHideAccessibleImages() = runBlocking {
        val provider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): android.database.Cursor {
                if (uri.path!!.contains("video")) throw SecurityException("Video access denied")
                return android.database.MatrixCursor(arrayOf("_id", "relative_path", "volume_name", "_display_name")).apply {
                    addRow(arrayOf(7L, "Pictures/Selected/", "external_primary", "visible.jpg"))
                }
            }
            override fun getType(uri: Uri) = "image/jpeg"
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 0
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("media", provider)
        val files = readPhoneMedia(ApplicationProvider.getApplicationContext())
        assertEquals(1, files.size)
        assertEquals("content://media/external_primary/images/media/7", files.single().uri.toString())
        assertEquals("external_primary/Pictures/Selected/", files.single().folder)
    }

    @Test fun sameNamesOnDifferentPathsAndVolumesRemainSeparate() {
        val files = listOf(
            PhoneMedia(Uri.parse("content://media/external/images/media/1"), "external/DCIM/Camera/", "a.jpg", false),
            PhoneMedia(Uri.parse("content://media/external/video/media/2"), "external/DCIM/Camera/", "b.mp4", true),
            PhoneMedia(Uri.parse("content://media/external/images/media/3"), "external/Pictures/Camera/", "c.jpg", false),
            PhoneMedia(Uri.parse("content://media/external/images/media/4"), "sdcard/DCIM/Camera/", "d.jpg", false)
        )
        assertEquals(listOf(2, 1, 1), phoneFolders(files).values.map { it.size })
        assertTrue(phoneFolders(emptyList()).isEmpty())
    }

    @Test fun onlyActualMediaItemsUseMediaStoreAccess() {
        assertTrue(isMediaStoreUri(Uri.parse("content://media/external/images/media/1")))
        assertTrue(isMediaStoreUri(Uri.parse("content://media/external_primary/video/media/2")))
        assertFalse(isMediaStoreUri(Uri.parse("content://com.android.providers.media.documents/document/image:1")))
        assertFalse(isMediaStoreUri(Uri.parse("content://media/external/images/media")))
    }

    @Test fun unavailableMediaCannotBePersistedAsSaf() {
        val documents = LocalDocuments(ApplicationProvider.getApplicationContext())
        val uri = Uri.parse("content://media/external/images/media/999")
        assertFalse(documents.hasBackgroundRead(uri))
        assertThrows(IllegalStateException::class.java) { documents.persistRead(uri) }
    }

    @Test fun destinationIsScopedByServerAndAccount() = runBlocking {
        val preferences = ServerPreferences(ApplicationProvider.getApplicationContext())
        preferences.saveManualDestination("http://one/", "alice", listOf(1, 7))
        preferences.saveManualDestination("http://one/", "bob", listOf(2, 8))
        assertEquals(listOf(1L, 7L), preferences.manualDestination("http://one/", "alice"))
        assertEquals(listOf(2L, 8L), preferences.manualDestination("http://one/", "bob"))
        assertTrue(preferences.manualDestination("http://two/", "alice").isEmpty())
    }

    @Test fun managedAndSystemFoldersCannotBeChosen() {
        assertTrue(manualFolderAllowed(FolderDto(1, null, "root", "ROOT")))
        assertTrue(manualFolderAllowed(FolderDto(2, 1, "normal", "USER")))
        assertFalse(manualFolderAllowed(FolderDto(3, 1, "Camera", "CAMERA")))
        assertFalse(manualFolderAllowed(FolderDto(4, 1, "AutoUploads", "AUTO_UPLOADS")))
        assertFalse(manualFolderAllowed(FolderDto(5, 1, "backup", "USER", backupSource = "active")))
    }
}
