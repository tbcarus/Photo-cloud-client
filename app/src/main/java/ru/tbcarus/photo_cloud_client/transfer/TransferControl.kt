package ru.tbcarus.photo_cloud_client.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import javax.inject.Inject
import javax.inject.Singleton

/** Остановка относится к прогону, а не к файлу: Room остаётся источником восстановления. */
@Singleton
class TransferControl @Inject constructor() {
    private val permissionMutex = kotlinx.coroutines.sync.Mutex()
    suspend fun <T> permissions(block: suspend () -> T): T {
        permissionMutex.lock()
        try { return block() } finally { permissionMutex.unlock() }
    }

    private val lock = Any()
    private var generation = 0L
    private var paused = false
    private val holds = mutableSetOf<Long>()
    private val jobs = mutableSetOf<Job>()

    class Stopped : CancellationException("Передачи приостановлены")
    class Pause internal constructor(val generation: Long, val jobs: List<Job>, internal val hold: Boolean = false) {
        suspend fun await() { jobs.forEach { it.join() } }
    }

    fun stop(): Pause = synchronized(lock) {
        paused = true
        generation++
        val running = jobs.toList()
        running.forEach { it.cancel(Stopped()) }
        Pause(generation, running)
    }

    fun <T> stop(action: () -> T): T = synchronized(lock) {
        stop()
        action()
    }

    fun pause(): Pause = synchronized(lock) {
        generation++
        holds.add(generation)
        val running = jobs.toList()
        running.forEach { it.cancel(Stopped()) }
        Pause(generation, running, hold = true)
    }

    fun resume(pause: Pause? = null) = synchronized(lock) {
        if (pause?.hold == true) {
            holds.remove(pause.generation)
        } else if (pause == null || pause.generation == generation) {
            generation++
            paused = false
        }
    }

    fun snapshot(): Long = synchronized(lock) { generation }

    fun check(expected: Long) = synchronized(lock) {
        if (paused || holds.isNotEmpty() || expected != generation) throw java.io.IOException("Передачи приостановлены")
    }

    fun login(save: () -> Unit) = synchronized(lock) {
        save()
        generation++
        paused = false
    }

    suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(lock) {
            if (paused || holds.isNotEmpty()) throw Stopped()
            jobs.add(job)
        }
        try {
            currentCoroutineContext().ensureActive()
            block()
        } finally { synchronized(lock) { jobs.remove(job) } }
    }
}
