package ru.tbcarus.photo_cloud_client.transfer

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TransferControlTest {
    @Test fun staleResumeCannotUndoLogoutAndOldHttpGenerationCannotRunAfterLogin() = runBlocking {
        val control = TransferControl()
        val initial = control.snapshot()
        val addressPause = control.stop()
        control.stop()
        control.resume(addressPause)
        try { control.run { fail("Must remain paused") }; fail() } catch (_: TransferControl.Stopped) { }
        control.login { }
        try { control.check(initial); fail() } catch (_: java.io.IOException) { }
        assertEquals(42, control.run { 42 })
    }

    @Test fun loginCannotReleaseAddressChangeWhileQueuesAreBeingMoved() = runBlocking {
        val control = TransferControl()
        val pause = control.pause()
        control.login { }
        try { control.run { fail() }; fail() } catch (_: TransferControl.Stopped) { }
        control.resume(pause)
        assertEquals(42, control.run { 42 })
    }

    @Test fun pauseWaitsForSynchronousWorkBeforeAllowingRebind() = runBlocking {
        val control = TransferControl()
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val run = launch(Dispatchers.IO) { control.run { started.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) } }
        assertTrue(withContext(Dispatchers.IO) { started.await(5, java.util.concurrent.TimeUnit.SECONDS) })
        val pause = control.stop()
        assertFalse(run.isCompleted)
        release.countDown()
        withTimeout(5000) { pause.await(); run.join() }
        assertTrue(run.isCancelled)
    }
}
