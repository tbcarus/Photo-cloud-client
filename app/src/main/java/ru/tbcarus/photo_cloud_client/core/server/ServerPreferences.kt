package ru.tbcarus.photo_cloud_client.core.server

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

enum class LibraryViewMode(val columns: Int) {
    LIST(0), TILES_2(2), TILES_3(3), GALLERY(4);

    companion object {
        val DEFAULT = TILES_3
        val CAMERA_DEFAULT = GALLERY
    }
}

enum class BackupNetworkMode { WIFI_ONLY, WIFI_AND_MOBILE }

private val Context.dataStore by preferencesDataStore(name = "settings")

@Singleton
class ServerPreferences @Inject constructor(
    @ApplicationContext private val context: Context
) {
    @Inject lateinit var database: dagger.Lazy<AppDatabase>
    private val addressMutex = Mutex()
    private val OLD_URL = stringPreferencesKey("address_change_old_url")
    private val ACCOUNT = stringPreferencesKey("address_change_account")
    private val IP_KEY = stringPreferencesKey("ip")
    private val PORT_KEY = stringPreferencesKey("port")
    private val BACKUP_NETWORK_KEY = stringPreferencesKey("backup_network_mode")
    private val BACKUP_PAUSED_KEY = booleanPreferencesKey("backup_paused")

    fun backupPaused(): Flow<Boolean> = context.dataStore.data.map { it[BACKUP_PAUSED_KEY] ?: false }

    internal suspend fun saveBackupPaused(paused: Boolean) {
        context.dataStore.edit { it[BACKUP_PAUSED_KEY] = paused }
    }

    /** Последние начатые ходы переживают остановку процесса и исчерпание бюджета Worker. */
    private val LAST_UPLOAD_QUEUE = stringPreferencesKey("last_upload_queue")
    private val LAST_SAF_SOURCE = stringPreferencesKey("last_saf_upload_source")

    suspend fun lastUploadQueue(): String? = context.dataStore.data.first()[LAST_UPLOAD_QUEUE]
    suspend fun saveLastUploadQueue(queue: String) { context.dataStore.edit { it[LAST_UPLOAD_QUEUE] = queue } }
    suspend fun lastSafUploadSource(): Long? = context.dataStore.data.first()[LAST_SAF_SOURCE]?.toLongOrNull()
    suspend fun saveLastSafUploadSource(id: Long) { context.dataStore.edit { it[LAST_SAF_SOURCE] = id.toString() } }

    private val LIBRARY_VIEW_KEY = stringPreferencesKey("library_view_mode")

    private val CAMERA_VIEW_KEY = stringPreferencesKey("camera_view_mode")
    private val PHONE_FOLDER_VIEW_KEY = stringPreferencesKey("phone_folder_view_mode")

    fun phoneFolderViewMode(): Flow<LibraryViewMode> = context.dataStore.data.map { saved ->
        LibraryViewMode.entries.firstOrNull { it != LibraryViewMode.GALLERY && it.name == saved[PHONE_FOLDER_VIEW_KEY] }
            ?: LibraryViewMode.DEFAULT
    }

    suspend fun savePhoneFolderViewMode(mode: LibraryViewMode) {
        require(mode != LibraryViewMode.GALLERY)
        context.dataStore.edit { it[PHONE_FOLDER_VIEW_KEY] = mode.name }
    }

    private fun uploadKey(server: String, account: String) = stringPreferencesKey("manual_destination:$server:$account")

    suspend fun manualDestination(server: String, account: String): List<Long> =
        context.dataStore.data.first()[uploadKey(server, account)]?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    suspend fun saveManualDestination(server: String, account: String, path: List<Long>) {
        context.dataStore.edit { it[uploadKey(server, account)] = path.joinToString(",") }
    }

    fun libraryViewMode(isCamera: Boolean = false): Flow<LibraryViewMode> = context.dataStore.data.map { saved ->
        LibraryViewMode.entries.firstOrNull { it.name == saved[if (isCamera) CAMERA_VIEW_KEY else LIBRARY_VIEW_KEY] }
            ?: if (isCamera) LibraryViewMode.CAMERA_DEFAULT else LibraryViewMode.DEFAULT
    }

    suspend fun saveLibraryViewMode(mode: LibraryViewMode, isCamera: Boolean = false) {
        context.dataStore.edit { it[if (isCamera) CAMERA_VIEW_KEY else LIBRARY_VIEW_KEY] = mode.name }
    }

    fun connection(): Flow<Pair<String?, String?>> = context.dataStore.data.map {
        val saved = recoverAddress()
        saved[IP_KEY] to saved[PORT_KEY]
    }

    fun getIp(): Flow<String?> = connection().map { it.first }
    fun getPort(): Flow<String?> = connection().map { it.second }

    fun backupNetworkMode(): Flow<BackupNetworkMode> = context.dataStore.data.map {
        if (it[BACKUP_NETWORK_KEY] == BackupNetworkMode.WIFI_AND_MOBILE.name) BackupNetworkMode.WIFI_AND_MOBILE
        else BackupNetworkMode.WIFI_ONLY
    }

    suspend fun saveBackupNetworkMode(mode: BackupNetworkMode) {
        context.dataStore.edit { it[BACKUP_NETWORK_KEY] = mode.name }
    }

    suspend fun saveConnection(ip: String, port: String) = addressMutex.withLock {
        recoverLocked()
        context.dataStore.edit { preferences ->
            preferences[IP_KEY] = ip
            preferences[PORT_KEY] = port
        }
        Unit
    }
    /** Журнал записан раньше Room: после гибели процесса повторяем идемпотентную транзакцию до выдачи URL. */
    suspend fun rebindConnection(ip: String, port: String, oldUrl: String, account: String) = addressMutex.withLock {
        withContext(NonCancellable) {
            recoverLocked()
            context.dataStore.edit {
                it[IP_KEY] = ip
                it[PORT_KEY] = port
                it[OLD_URL] = oldUrl
                it[ACCOUNT] = account
            }
            recoverLocked()
        }
        Unit
    }

    private suspend fun recoverAddress() = addressMutex.withLock { recoverLocked() }

    private suspend fun recoverLocked(): androidx.datastore.preferences.core.Preferences {
        val saved = context.dataStore.data.first()
        val oldUrl = saved[OLD_URL] ?: return saved
        val account = checkNotNull(saved[ACCOUNT])
        val newUrl = checkNotNull(buildBaseUrl(saved[IP_KEY], saved[PORT_KEY]))
        database.get().serverAddressDao().rebind(oldUrl, newUrl, account)
        return context.dataStore.edit {
            it[uploadKey(oldUrl, account)]?.let { path ->
                it[uploadKey(newUrl, account)] = path
                it.remove(uploadKey(oldUrl, account))
            }
            it.remove(OLD_URL); it.remove(ACCOUNT)
        }
    }
}
