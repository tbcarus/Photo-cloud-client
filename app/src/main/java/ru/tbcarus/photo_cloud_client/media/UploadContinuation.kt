package ru.tbcarus.photo_cloud_client.media

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Не теряет продолжение за RUNNING и объединяет сигналы разового и периодического прогонов. */
internal object UploadContinuation {
    private val mutex = Mutex()

    suspend fun enqueue(manager: WorkManager, name: String, request: OneTimeWorkRequest) = mutex.withLock {
        val work = manager.getWorkInfosForUniqueWork(name).await()
        if (work.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }) return@withLock
        manager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request).await()
    }
}
