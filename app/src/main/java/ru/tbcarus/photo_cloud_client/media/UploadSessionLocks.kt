package ru.tbcarus.photo_cloud_client.media

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Сериализация только одного UUID; ожидание другого файла не задерживает GET. */
internal object UploadSessionLocks {
    private class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val entries = mutableMapOf<String, Entry>()

    suspend fun <T> withSession(id: String, action: suspend () -> T): T {
        val entry = synchronized(entries) { entries.getOrPut(id) { Entry() }.also { it.users++ } }
        try {
            return entry.mutex.withLock { action() }
        } finally {
            synchronized(entries) { if (--entry.users == 0) entries.remove(id) }
        }
    }
}
