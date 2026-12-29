package ru.tbcarus.photo_cloud_client.media

import android.content.Context
import androidx.work.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.tbcarus.photo_cloud_client.backup.BackupAccountProvider
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Room — журнал пробуждений. Наблюдение за изменениями не опрашивает пустую БД по таймеру. */
@Singleton
class PublicationScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessions: UploadSessionDao,
    private val accounts: BackupAccountProvider,
    private val network: AutomaticBackupNetwork
) {
    companion object {
        const val WORK_NAME = "upload_publication"
        private const val ORIGIN_TAG = "publication_origin:"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private var running: UUID? = null
    private var started = false
    private val changed = Channel<Unit>(Channel.CONFLATED)
    internal var wallTime: () -> Long = System::currentTimeMillis
    internal var waitForDeadline: suspend (Long) -> Unit = { delayMs ->
        withTimeoutOrNull(delayMs.coerceAtLeast(1)) { changed.receive() }
        Unit
    }
    private val manager get() = WorkManager.getInstance(context)

    @Synchronized fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(sessions.observePublication(), accounts.observe()) { _, _ -> Unit }.collect {
                try { signal() } catch (e: CancellationException) { throw e }
                catch (e: Exception) { android.util.Log.e("PublicationScheduler", "Не удалось поставить сверку", e) }
            }
        }
    }

    internal suspend fun pending(): List<UploadSessionRecord> {
        val account = accounts.current() ?: return emptyList()
        val records = sessions.awaitingPublication(account.serverUrl, account.accountId)
        val automatic = records.any { it.sourceKind != "MANUAL" } && try { network.current() != null }
            catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        return records.filter { it.sourceKind == "MANUAL" || automatic }
    }

    suspend fun signal() = gate.withLock {
        changed.trySend(Unit)
        if (running == null) scheduleLocked()
    }

    internal suspend fun begin(id: UUID): Boolean = gate.withLock {
        if (running != null) false else { running = id; true }
    }

    internal suspend fun finish(id: UUID) = gate.withLock {
        if (running == id) running = null
        // Сигнал после этой выборки увидит running == null и обновит ожидающую работу.
        scheduleLocked()
    }

    internal suspend fun waitForChange(delayMs: Long) {
        waitForDeadline(delayMs)
    }

    private suspend fun scheduleLocked() {
        val due = pending().minOfOrNull { it.nextPollAt } ?: return
        val work = manager.getWorkInfosForUniqueWork(WORK_NAME).await()
        val waiting = work.firstOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        if (waiting != null) {
            if (waiting.nextScheduleTimeMillis <= due && waiting.state != WorkInfo.State.BLOCKED) return
            val origin = waiting.tags.firstOrNull { it.startsWith(ORIGIN_TAG) }
                ?.removePrefix(ORIGIN_TAG)?.toLongOrNull() ?: wallTime()
            // updateWork не отменяет запрос при гонке ENQUEUED → RUNNING.
            manager.updateWork(request(due, origin, waiting.id)).await()
        } else {
            val policy = if (work.any { it.state == WorkInfo.State.RUNNING }) ExistingWorkPolicy.APPEND_OR_REPLACE
                else ExistingWorkPolicy.KEEP
            manager.enqueueUniqueWork(WORK_NAME, policy,
                request(due, wallTime())).await()
        }
    }

    private fun request(due: Long, origin: Long, id: UUID = UUID.randomUUID()) =
        OneTimeWorkRequestBuilder<PublicationWorker>()
            .setId(id)
            .setInitialDelay((due - origin).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(ORIGIN_TAG + origin)
            .build()
}
