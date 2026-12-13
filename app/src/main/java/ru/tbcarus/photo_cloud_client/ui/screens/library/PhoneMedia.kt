package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PhoneMedia(val uri: Uri, val folder: String, val name: String, val video: Boolean)

internal fun phonePermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

internal fun fullPhoneAccess(context: Context): Boolean = phonePermissions().take(if (Build.VERSION.SDK_INT >= 33) 2 else 1)
    .all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

internal suspend fun readPhoneMedia(context: Context): List<PhoneMedia> = withContext(Dispatchers.IO) {
    buildList {
        for (video in listOf(false, true)) {
            val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            try {
                context.contentResolver.query(collection, arrayOf("_id", "relative_path", "volume_name", "_display_name"),
                    null, null, "date_added DESC")?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val volume = cursor.getString(2) ?: "external"
                        val path = cursor.getString(1) ?: ""
                        val volumeCollection = if (video) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)
                        add(PhoneMedia(ContentUris.withAppendedId(volumeCollection, cursor.getLong(0)),
                            "$volume/$path", cursor.getString(3) ?: "?", video))
                    }
                }
            } catch (_: SecurityException) { /* Фото и видео могут иметь разные разрешения. */ }
        }
    }
}

internal fun phoneFolders(media: List<PhoneMedia>): Map<String, List<PhoneMedia>> =
    media.groupBy { it.folder }.toSortedMap()
