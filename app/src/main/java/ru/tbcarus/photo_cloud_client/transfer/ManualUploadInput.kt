package ru.tbcarus.photo_cloud_client.transfer

import android.net.Uri

data class ManualUploadInput(val uri: Uri, val destination: UploadDestination)
