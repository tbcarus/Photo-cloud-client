package ru.tbcarus.photo_cloud_client.media

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import java.io.IOException
import retrofit2.Call
import retrofit2.Response
import retrofit2.awaitResponse
import javax.inject.Inject
import javax.inject.Singleton

/** Допуск одного целого файла, после подготовки и перед первым сетевым запросом его отправки. */
@Singleton
class AutomaticBackupPause @Inject constructor(private val preferences: ServerPreferences) {
    private val mutex = Mutex()
    val paused = preferences.backupPaused()

    suspend fun isPaused(): Boolean = mutex.withLock { paused.first() }

    suspend fun setPaused(value: Boolean) = withContext(NonCancellable) {
        mutex.withLock { preferences.saveBackupPaused(value) }
    }

    // Успешный допуск — начало отправки файла. Блокировка не удерживается во время сети:
    // переключатель сохраняется сразу, а допущенные Camera и SAF заканчивают свои файлы.
    internal suspend fun <T> admitFile(start: () -> T): T = mutex.withLock {
        if (paused.first()) throw Paused()
        start()
    }

    /** enqueue выполняется под тем же Mutex, что и запись паузы; ожидание ответа — уже без него. */
    suspend fun <T> sendFirst(call: Call<T>): Response<T> = coroutineScope {
        val response = admitFile {
            async(start = CoroutineStart.UNDISPATCHED) { call.awaitResponse() }
        }
        response.await()
    }

    class Paused : IOException("Automatic backup paused")
}
