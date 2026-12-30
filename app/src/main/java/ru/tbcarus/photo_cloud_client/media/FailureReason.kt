package ru.tbcarus.photo_cloud_client.media

/**
 * Причина перехода записи в [MediaFileStatus.FAILED].
 * HTTP-коды намеренно не схлопываются в один reason — конкретный код нужен для UI.
 */
enum class FailureReason {
    CHECKSUM_IO,     // временная IO-ошибка при чтении/хэшировании — единственная retryable
    FILE_NOT_FOUND,  // файл не открывается / удалён / перемещён
    PERMISSION,      // SecurityException при доступе к файлу
    NOT_IMAGE,       // не image (на текущем этапе грузим только фото)
    SIZE_UNKNOWN,
    FILE_TOO_LARGE,
    HTTP_400,
    HTTP_409,
    HTTP_413,
    CHANGED_DURING_UPLOAD, // checksum принятых Server байтов снова не совпал после лимита восстановлений (Q-02)
    PUBLICATION_UNKNOWN, // Назначение проверено, копия пока не найдена; UUID сохранён для ручного повтора.
    PUBLICATION_CONFLICT, // Назначение занято другим содержимым; автоматический повтор запрещён.
    UNKNOWN;

    /** Сейчас автоматически повторяем только временные IO-ошибки checksum. */
    val isRetryable: Boolean
        get() = this == CHECKSUM_IO
}
