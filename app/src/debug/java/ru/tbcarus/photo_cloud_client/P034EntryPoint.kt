package ru.tbcarus.photo_cloud_client

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import ru.tbcarus.photo_cloud_client.auth.AuthRepository
import ru.tbcarus.photo_cloud_client.backup.BackupSourceRepository
import ru.tbcarus.photo_cloud_client.backup.FolderBackupScheduler
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.AutomaticBackupPause
import ru.tbcarus.photo_cloud_client.media.SyncScheduler
import ru.tbcarus.photo_cloud_client.transfer.ManualUploadQueue

/** Доступ инструментального стенда к штатным зависимостям; отсутствует в release. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface P034EntryPoint {
    fun database(): AppDatabase
    fun preferences(): ServerPreferences
    fun baseUrl(): BaseUrlProvider
    fun auth(): AuthRepository
    fun pause(): AutomaticBackupPause
    fun camera(): SyncScheduler
    fun saf(): FolderBackupScheduler
    fun sources(): BackupSourceRepository
    fun library(): ManualUploadQueue
    fun folders(): ru.tbcarus.photo_cloud_client.transfer.FolderUploadPreparer
    fun admission(): ru.tbcarus.photo_cloud_client.media.UploadAdmission
}
