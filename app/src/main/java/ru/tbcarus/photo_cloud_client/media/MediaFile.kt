package ru.tbcarus.photo_cloud_client.media

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "media_files", indices = [Index(value = ["mediaStoreId", "uri"])])
data class MediaFile(
    val mediaStoreId: Long,
    val serverFileId: Long? = null, // ID файла на сервере, null до загрузки
    @PrimaryKey val uri: String,
    val displayName: String,        // DISPLAY_NAME из MediaStore
    val relativePath: String?,      // RELATIVE_PATH из MediaStore (DCIM/Camera/, Pictures/…)
    val mimeType: String,
    val size: Long,
    val createdAt: Long,            // DATE_TAKEN либо запасная дата MediaStore (ms)
    val lastModified: Long,         // DATE_MODIFIED из MediaStore, нормализован в milliseconds
    val checksum: String?,          // SHA-256, null пока не посчитан
    val status: MediaFileStatus = MediaFileStatus.PENDING,
    val failureReason: FailureReason? = null, // причина последнего FAILED, null если не падал
    val retryCount: Int = 0,        // число попыток, закончившихся FAILED (для лимита auto-retry)
    val lastFailureAt: Long? = null, // время последнего FAILED (ms), для cooldown
    // Подтверждённые несовпадения checksum ответа upload с локальным (Q-02). Успешный hash его не обнуляет,
    // в отличие от retryCount: иначе лимит автоматических восстановлений не действовал бы.
    val uploadMismatchCount: Int = 0,
    val collection: MediaCollection = MediaCollection.IMAGE,
    val dateTaken: Long? = null
)
