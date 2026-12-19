package ru.tbcarus.photo_cloud_client.transfer

import ru.tbcarus.photo_cloud_client.backup.BackupAccount

/** Представление существующих очередей, без собственного состояния выполнения. */
data class TransferOperation(
    val id: String,
    val category: ManualUploadCategory,
    val title: String,
    val upload: ManualUploadOperation? = null,
    val preparation: FolderUploadPreparation? = null,
    val download: TransferState? = null
) {
    val jobs get() = upload?.jobs.orEmpty()
    val total get() = jobs.size
    val saved get() = upload?.saved ?: 0
    val cancelled get() = upload?.cancelled ?: 0
    val failed get() = upload?.failed ?: 0
    val createdAt get() = preparation?.createdAt ?: jobs.firstOrNull()?.createdAt ?: when (val state = download) {
        is TransferState.Running -> state.startedAt
        is TransferState.AwaitingDestination -> state.startedAt
        is TransferState.Finished -> state.startedAt
        else -> null
    }
    val destination get() = preparation?.destinationName ?: jobs.firstOrNull()?.destinationName ?: "Облако"
    val cloudPath get() = preparation?.uploadedRootPath ?: jobs.firstOrNull()?.destinationPath.orEmpty()
    val server get() = preparation?.serverUrl ?: jobs.firstOrNull()?.serverUrl
    val account get() = preparation?.accountId ?: jobs.firstOrNull()?.accountId
    val canOpen get() = cloudPath.isNotEmpty() && (saved > 0 || preparation?.uploadedRootPath?.isNotEmpty() == true)
    val status: String get() = when {
        download != null -> when (val state = download) {
            is TransferState.Running -> if (state.saving) "Сохранение файла" else "Скачивание и проверка файла"
            is TransferState.AwaitingDestination -> "Выберите место сохранения"
            is TransferState.Finished -> when {
                state.cancelled -> "Скачивание отменено"
                state.issues.isNotEmpty() || state.stopReason != null -> "Не удалось скачать или сохранить файл"
                else -> "Файл сохранён"
            }
            else -> ""
        }
        preparation != null && preparation.state != FolderUploadPreparation.COMPLETED -> when (preparation.state) {
            FolderUploadPreparation.PREPARING -> "Подготовка папки"
            FolderUploadPreparation.FAILED -> "Ошибка подготовки"
            FolderUploadPreparation.CANCELLED -> "Подготовка отменена"
            else -> "Ожидает подготовки"
        }
        total == 0 -> if (preparation?.fileCount == 0) "Пустая папка сохранена" else "Файловых записей не осталось"
        category == ManualUploadCategory.FINISHED -> when {
            cancelled == total -> "Загрузка отменена"
            cancelled > 0 -> "Завершено частично"
            else -> "Сохранено в облаке"
        }
        upload?.processing ?: 0 > 0 -> "Обработка / ожидание продолжения"
        category == ManualUploadCategory.ATTENTION -> "Требует внимания"
        else -> "Ожидает загрузки"
    }
    val statistics get() = buildList {
        if (total > 0) add("Сохранено $saved из $total ${if (total % 10 == 1 && total % 100 != 11) "файла" else "файлов"}")
        if (failed > 0) add("Ошибок: $failed")
        if (cancelled > 0) add("Отменено: $cancelled")
    }.joinToString(" · ")
}

fun transferOperations(jobs: List<ManualUploadJob>, preparations: List<FolderUploadPreparation>,
                       transfer: TransferState, account: BackupAccount?): List<TransferOperation> {
    if (account == null) return emptyList()
    val uploads = manualUploadOperations(jobs, account).associateBy { it.operationId }
    val folders = preparations.filter { it.serverUrl == account.serverUrl && it.accountId == account.accountId }.associateBy { it.operationId }
    val result = (uploads.keys + folders.keys).map { id ->
        val upload = uploads[id]
        val folder = folders[id]
        val category = when {
            folder == null -> upload!!.category
            folder.state == FolderUploadPreparation.FAILED -> ManualUploadCategory.ATTENTION
            folder.state == FolderUploadPreparation.PREPARING -> ManualUploadCategory.PROCESSING
            folder.state in setOf(FolderUploadPreparation.QUEUED, FolderUploadPreparation.WAITING) -> ManualUploadCategory.WAITING
            upload != null -> upload.category
            folder.state == FolderUploadPreparation.COMPLETED && folder.fileCount > 0 -> ManualUploadCategory.FINISHED
            else -> ManualUploadCategory.FINISHED
        }
        TransferOperation(id, category, folder?.sourceName ?: upload!!.jobs.let {
            if (it.size == 1) it.single().name else "Загрузка в «${it.first().destinationName ?: "Облако"}»"
        }, upload, folder)
    }.toMutableList()
    if (transfer != TransferState.Idle) {
        val category = when (transfer) {
            is TransferState.Running -> ManualUploadCategory.PROCESSING
            is TransferState.AwaitingDestination -> ManualUploadCategory.ATTENTION
            is TransferState.Finished -> if (transfer.issues.isNotEmpty() || (!transfer.cancelled && transfer.stopReason != null))
                ManualUploadCategory.ATTENTION else ManualUploadCategory.FINISHED
            else -> ManualUploadCategory.FINISHED
        }
        val id = when (transfer) {
            is TransferState.Running -> transfer.id
            is TransferState.AwaitingDestination -> transfer.id
            is TransferState.Finished -> transfer.id
            else -> 0
        }
        val name = when (transfer) {
            is TransferState.Running -> transfer.currentName
            is TransferState.AwaitingDestination -> transfer.fileName
            is TransferState.Finished -> transfer.savedName ?: transfer.originalName ?: transfer.issues.firstOrNull()?.name
            else -> null
        }
        result += TransferOperation("download-$id", category, name ?: "Скачивание файла", download = transfer)
    }
    return result.sortedWith(compareBy<TransferOperation> { it.category.ordinal }.thenBy { it.createdAt ?: Long.MAX_VALUE })
}

fun transferIndicator(operations: List<TransferOperation>): String = buildList {
    val processing = operations.count { it.category == ManualUploadCategory.PROCESSING }
    val waiting = operations.count { it.category == ManualUploadCategory.WAITING }
    val attention = operations.count { it.category == ManualUploadCategory.ATTENTION }
    if (processing > 0) add("В обработке: $processing")
    if (waiting > 0) add("Ожидают: $waiting")
    if (attention > 0) add("Требуют внимания: $attention")
}.joinToString(" · ")
