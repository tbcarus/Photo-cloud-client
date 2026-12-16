package ru.tbcarus.photo_cloud_client.core.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class ServerAddressDao {
    @Query("UPDATE backup_sources SET serverUrl = :newUrl WHERE serverUrl = :oldUrl AND accountId = :account")
    protected abstract suspend fun sources(oldUrl: String, newUrl: String, account: String)

    @Query("UPDATE manual_upload_jobs SET serverUrl = :newUrl WHERE serverUrl = :oldUrl AND accountId = :account")
    protected abstract suspend fun manual(oldUrl: String, newUrl: String, account: String)

    @Query("UPDATE upload_sessions SET serverUrl = :newUrl WHERE serverUrl = :oldUrl AND accountId = :account AND sourceKind IN ('SAF', 'MANUAL')")
    protected abstract suspend fun sessions(oldUrl: String, newUrl: String, account: String)

    @Query("UPDATE folder_upload_preparations SET serverUrl = :newUrl WHERE serverUrl = :oldUrl AND accountId = :account")
    protected abstract suspend fun folders(oldUrl: String, newUrl: String, account: String)

    @Transaction
    open suspend fun rebind(oldUrl: String, newUrl: String, account: String) {
        sources(oldUrl, newUrl, account)
        manual(oldUrl, newUrl, account)
        folders(oldUrl, newUrl, account)
        sessions(oldUrl, newUrl, account)
    }
}
