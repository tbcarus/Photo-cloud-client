package ru.tbcarus.photo_cloud_client.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** Один ход — целый файл; все SAF-папки представляются одной очередью. */
enum class UploadQueue { CAMERA, SAF, LIBRARY }

/**
 * Общий допуск multipart и resumable в единственном процессе WorkManager.
 * В Room остаются UUID и ожидания публикации, а не аренда погибшего Worker.
 * Под mutex выполняются только выбор и чтение Room; сеть и ожидание хода — снаружи.
 */
@Singleton
class UploadAdmission @Inject constructor(private val sessions: UploadSessionDao) {
    @Inject lateinit var preferences: ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
    /** Курсор считывается один раз на экземпляр процесса; обновляется до выдачи права. */
    private var restored = false
    /** Защищает выбор очереди, владельца и регистрацию следующих кандидатов. */
    private val gate = Mutex()
    /** Готовые головы очередей, зарегистрированные до ожидания занятого канала. */
    private val waiting = mutableListOf<Ticket>()
    /** Последняя допущенная очередь; при старте первый круг начинается с Camera. */
    private var last = UploadQueue.LIBRARY
    /** Только живой coroutine владеет каналом; finally освобождает его и при отмене. */
    private var owner: Ticket? = null

    /** Кандидат хранит проверку актуальной сети/паузы и бюджет своего Worker. */
    private class Ticket(val queue: UploadQueue, val budget: WorkBudget, val eligible: suspend () -> Boolean) {
        /** Завершается один раз: true — право на файл, false — ждать внешнего события. */
        val ready = CompletableDeferred<Boolean>()
    }

    /** null: сейчас нет допуска. Повтор ставит освобождение публикации или обычный триггер очереди. */
    suspend fun acquire(queue: UploadQueue, budget: WorkBudget, eligible: suspend () -> Boolean = { true }): Lease? {
        val ticket = Ticket(queue, budget, eligible)
        try {
            gate.withLock { waiting += ticket; dispatch() }
            val granted = withTimeoutOrNull(budget.remainingMs()) { ticket.ready.await() } == true
            if (granted) return Lease { release(ticket) }
        } catch (error: Throwable) {
            release(ticket)
            throw error
        }
        release(ticket)
        return null
    }

    /** Повторный release безопасен, в том числе при гонке выдачи права с отменой await. */
    class Lease internal constructor(private val finish: suspend () -> Unit) {
        suspend fun release() = finish()
    }

    private suspend fun release(ticket: Ticket) = withContext(NonCancellable) {
        gate.withLock {
            waiting.remove(ticket)
            if (owner === ticket) owner = null
            dispatch()
        }
    }

    private suspend fun dispatch() {
        check(SyncConfig.MAX_CONCURRENT_UPLOADS == 1) { "Параллельная передача файлов пока не поддерживается" }
        if (owner != null) return
        if (!restored && ::preferences.isInitialized) {
            val savedQueue = preferences.lastUploadQueue()
            last = UploadQueue.entries.firstOrNull { it.name == savedQueue } ?: UploadQueue.LIBRARY
            restored = true
        }
        // complete записывает ожидание до освобождения Lease: окна двойного допуска нет.
        if (sessions.countActivePublications() >= SyncConfig.MAX_PENDING_PUBLICATIONS) {
            waiting.forEach { it.ready.complete(false) }
            waiting.clear()
            return
        }
        for (step in 1..UploadQueue.entries.size) {
            val queue = UploadQueue.entries[(last.ordinal + step) % UploadQueue.entries.size]
            for (ticket in waiting.filter { it.queue == queue }) {
                waiting.remove(ticket)
                // Сбой проверки доступности не оставляет кандидата без ответа и не блокирует соседей.
                val eligible = try { !ticket.budget.isExhausted() && ticket.eligible() }
                    catch (_: Exception) { false }
                if (!eligible) {
                    ticket.ready.complete(false)
                    continue
                }
                if (::preferences.isInitialized) preferences.saveLastUploadQueue(queue.name)
                owner = ticket
                last = queue
                ticket.ready.complete(true)
                return
            }
        }
    }
}
