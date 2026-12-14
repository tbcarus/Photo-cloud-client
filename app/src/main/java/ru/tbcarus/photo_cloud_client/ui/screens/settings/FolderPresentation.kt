package ru.tbcarus.photo_cloud_client.ui.screens.settings

import android.net.Uri
import android.provider.DocumentsContract
import ru.tbcarus.photo_cloud_client.backup.*

internal fun fileCount(count: Int): String {
    val noun = when {
        count % 100 in 11..14 -> "файлов"
        count % 10 == 1 -> "файл"
        count % 10 in 2..4 -> "файла"
        else -> "файлов"
    }
    return "$count $noun"
}

internal fun needsFolderAttention(source: BackupSource, counters: SourceFileCounters?): Boolean =
    source.registrationState == RegistrationState.REGISTRATION_FAILED ||
        (source.registrationState == RegistrationState.ACTIVE &&
            (source.accessState == SourceAccess.PERMISSION_LOST ||
                (counters?.failed ?: 0) + (counters?.skipped ?: 0) > 0))

internal fun folderStatus(source: BackupSource, counters: SourceFileCounters?): String = when {
    source.registrationState == RegistrationState.REMOTE_DISABLED -> "Резервное копирование отключено"
    source.registrationState == RegistrationState.REGISTRATION_FAILED -> "Не удалось подключить папку"
    source.registrationState == RegistrationState.PENDING_REGISTRATION -> "Ожидает подтверждения сервера"
    source.accessState == SourceAccess.PERMISSION_LOST -> "Требуется восстановить доступ"
    source.accessState == SourceAccess.UNAVAILABLE -> "Ожидание доступа к папке"
    source.scanErrors > 0 -> "Не все папки удалось прочитать; проверка повторится автоматически"
    (counters?.failed ?: 0) + (counters?.skipped ?: 0) > 0 ->
        "Не сохранены: ${fileCount((counters?.failed ?: 0) + (counters?.skipped ?: 0))}"
    (counters?.pending ?: 0) + (counters?.changed ?: 0) > 0 ->
        "Ожидают обработки и загрузки: ${fileCount((counters?.pending ?: 0) + (counters?.changed ?: 0))}"
    source.lastScanAt == null -> "Ожидание первой проверки"
    (counters?.synced ?: 0) == 0 -> "Файлы для копирования не обнаружены"
    else -> "Все обнаруженные файлы сохранены"
}

/** Путь можно интерпретировать только у стандартного провайдера; произвольные ID не показываем. */
internal fun localFolderPath(source: BackupSource): String {
    val uri = Uri.parse(source.treeUri)
    if (uri.authority != "com.android.externalstorage.documents") return "На устройстве: ${source.localName}"
    val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        ?: return "На устройстве: ${source.localName}"
    val storage = if (id.startsWith("primary:")) "Внутренняя память" else "Внешнее хранилище"
    val path = id.substringAfter(':', "")
    return if (path.isBlank()) storage else "$storage / $path"
}

internal data class FolderFileSummary(val total: Int, val saved: Int, val waiting: Int, val processing: Int,
                                      val errors: Int, val skipped: Int, val problems: List<BackupFile>)

internal fun folderFileSummary(files: List<BackupFile>): FolderFileSummary {
    val present = files.filter { it.missingSince == null }
    return FolderFileSummary(present.size,
        present.count { it.status == BackupFileStatus.SYNCED },
        present.count { it.status in setOf(BackupFileStatus.PENDING, BackupFileStatus.CHANGED, BackupFileStatus.ARCHIVED) },
        present.count { it.status in setOf(BackupFileStatus.UPLOADING, BackupFileStatus.ARCHIVING) },
        present.count { it.status in setOf(BackupFileStatus.FAILED, BackupFileStatus.CONFLICT) },
        present.count { it.status == BackupFileStatus.SKIPPED },
        present.filter { it.status in setOf(BackupFileStatus.FAILED, BackupFileStatus.CONFLICT, BackupFileStatus.SKIPPED) })
}

internal fun folderProblem(reason: String?): String = when {
    reason == null -> "Не удалось сохранить файл. Проверка повторится автоматически."
    reason.startsWith("FILE_TOO_LARGE") -> "Файл больше допустимого размера — 20 ГиБ"
    reason.startsWith("SIZE_UNKNOWN") -> "Хранилище не сообщило размер файла"
    reason.startsWith("DESTINATION_UNAVAILABLE") -> "Папка назначения занята; проверка повторится автоматически"
    reason.contains("checksum", ignoreCase = true) -> "Сохранённая версия отличается от ожидаемой"
    reason.contains("content://") || reason.contains("SAF") || reason.contains("Exception") -> "Не удалось прочитать файл или сохранить его в облаке"
    else -> reason.replace("Server", "сервер")
}
