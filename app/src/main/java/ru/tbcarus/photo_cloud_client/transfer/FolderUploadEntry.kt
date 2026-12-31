package ru.tbcarus.photo_cloud_client.transfer

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/** Журнал подготовки, недоступный файловой очереди до атомарной передачи всей операции. */
@Entity(tableName = "folder_upload_entries", primaryKeys = ["operationId", "documentId"],
    indices = [Index(value = ["operationId", "prepared", "depth", "ordinal"],
        orders = [Index.Order.ASC, Index.Order.ASC, Index.Order.DESC, Index.Order.ASC])],
    foreignKeys = [ForeignKey(entity = FolderUploadPreparation::class,
        parentColumns = ["operationId"], childColumns = ["operationId"], onDelete = ForeignKey.CASCADE)])
data class FolderUploadEntry(
    // Владелец сервера, аккаунта и назначения хранится только в операции.
    val operationId: String,
    // Устойчивый ID провайдера вместо позиции в повторно открытом Cursor.
    val documentId: String,
    val parentDocumentId: String?,
    val name: String?,
    val mimeType: String?,
    val size: Long?,
    // Версия исходного документа в миллисекундах, как у DocumentRow.
    val lastModified: Long?,
    val isDirectory: Boolean,
    val isVirtual: Boolean = false,
    val depth: Int = 0,
    val relativePath: String = "",
    // Порядок снимка нужен только для очереди, а не для возобновления чтения провайдера.
    val ordinal: Long = 0,
    // Для папки — её облачный путь, для файла — путь родителя.
    val targetPath: List<Long> = emptyList(),
    // Папка перечислена; файл проверен. Байты ещё не отправлены.
    val prepared: Boolean = false
)
