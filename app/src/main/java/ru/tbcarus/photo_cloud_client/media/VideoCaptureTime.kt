package ru.tbcarus.photo_cloud_client.media

import java.time.Instant

/** Только исходный DATE_TAKEN видео; createdAt содержит и запасные даты индекса. */
internal fun MediaFile.videoCapturedAt(nowMs: Long = System.currentTimeMillis()): String? {
    if (collection != MediaCollection.VIDEO) return null
    val taken = dateTaken?.takeIf { it > 0 && it <= nowMs } ?: return null
    return try {
        Instant.ofEpochMilli(taken).toString()
    } catch (_: RuntimeException) {
        null
    }
}
