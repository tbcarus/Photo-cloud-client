package ru.tbcarus.photo_cloud_client.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import ru.tbcarus.photo_cloud_client.core.server.BackupNetworkMode
import ru.tbcarus.photo_cloud_client.transfer.TransferControl

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AutomaticBackupPauseTest {
    @Test fun persistedPauseSurvivesNewControllerAndAddressChangeWithoutChangingOtherSettings() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val preferences = ServerPreferences(context)
        val pause = AutomaticBackupPause(preferences)
        pause.setPaused(false)
        assertFalse(pause.isPaused())
        preferences.saveLibraryViewMode(LibraryViewMode.LIST)
        preferences.saveLibraryViewMode(LibraryViewMode.TILES_2, true)
        preferences.savePhoneFolderViewMode(LibraryViewMode.TILES_3)
        pause.setPaused(true)
        preferences.saveConnection("192.168.1.20", "8181")
        val restored = ServerPreferences(context)
        val controller = AutomaticBackupPause(restored)
        assertTrue(controller.isPaused())
        try { controller.admitFile { Unit }; fail("Paused process cannot start a file") }
        catch (_: AutomaticBackupPause.Paused) { }
        assertEquals(LibraryViewMode.LIST, restored.libraryViewMode().first())
        assertEquals(LibraryViewMode.TILES_2, restored.libraryViewMode(true).first())
        assertEquals(LibraryViewMode.TILES_3, restored.phoneFolderViewMode().first())
        assertEquals(BackupNetworkMode.WIFI_ONLY, restored.backupNetworkMode().first())
        assertEquals(42, TransferControl().run { 42 })
        controller.setPaused(false)
        controller.admitFile { Unit }
    }

    @Test fun concurrentPauseAndAdmissionsAreOrderedAndAdmittedFileCanFinish() = runBlocking {
        val pause = AutomaticBackupPause(ServerPreferences(ApplicationProvider.getApplicationContext()))
        pause.setPaused(false)
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            pause.admitFile { Unit }
            firstStarted.complete(Unit)
            finishFirst.await()
            "complete"
        }
        firstStarted.await()
        val racers = (1..32).map { async(Dispatchers.Default) { runCatching { pause.admitFile { Unit } } } }
        pause.setPaused(true)
        racers.awaitAll()
        // После завершения записи ни один новый допуск не проходит; активный файл не отменён.
        repeat(32) {
            try { pause.admitFile { Unit }; fail("Admission after pause commit") }
            catch (_: AutomaticBackupPause.Paused) { }
        }
        assertFalse(first.isCompleted)
        finishFirst.complete(Unit)
        assertEquals("complete", first.await())
    }
}
