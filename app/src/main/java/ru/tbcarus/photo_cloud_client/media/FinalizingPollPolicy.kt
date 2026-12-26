package ru.tbcarus.photo_cloud_client.media

/** Быстрые сверки относительно начала ожидания, затем отдельные отложенные прогоны. */
internal object FinalizingPollPolicy {
    val earlyOffsetsMs = listOf(2_000L, 5_000L, 10_000L)
    const val PERIOD_MS = 15_000L

    fun nextAt(start: Long?, now: Long, previous: Long): Long {
        val after = maxOf(now, previous)
        return start?.let { origin -> earlyOffsetsMs.map { origin + it }.firstOrNull { it > after } }
            ?: (after + PERIOD_MS)
    }

    fun isShort(start: Long?, due: Long): Boolean =
        start != null && due <= start + earlyOffsetsMs.last()

    fun delayMs(due: Long, now: Long): Long = (due - now).coerceIn(0, PERIOD_MS)
}
