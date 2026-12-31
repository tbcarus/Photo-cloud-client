package ru.tbcarus.photo_cloud_client

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.transfer.*
import java.io.File

/** Отдельный AVD: штатные Hilt Workers, Room и сохраняемые SAF grants; HTTP обслуживает фикстура. */
@RunWith(AndroidJUnit4::class)
class P051WorkManagerTest {
    @Test fun nestedAndEmptyTreeThroughSafRoomAndWorkManager() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("p051.live") == "1")
        val port = requireNotNull(args.getString("p051.port")).toInt()
        require(port != 8080)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = EntryPointAccessors.fromApplication(context, P034EntryPoint::class.java)
        val db = entry.database()
        require(db.folderUploadDao().observeAll().first().isEmpty()) { "Нужен чистый отдельный AVD" }
        entry.pause().setPaused(true)
        entry.preferences().saveConnection("10.0.2.2", port.toString())
        entry.baseUrl().reload()
        entry.auth().saveTokens(entry.auth().login("p051@test.local", "fixture").getOrThrow())
        val grants = CompletableDeferred<Pair<Uri, Uri>>()
        context.sendOrderedBroadcast(Intent().setComponent(ComponentName("ru.tbcarus.photo_cloud_client.test",
            P051DocumentsProvider.GrantReceiver::class.java.name)).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
            null, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val extras = getResultExtras(false)
                    grants.complete(Uri.parse(extras.getString("tree")) to Uri.parse(extras.getString("ready")))
                }
            }, null, 0, null, null)
        val (tree, ready) = withTimeout(30_000) { grants.await() }
        val destination = UploadDestination(1, true, "Root", listOf(1))
        entry.library().enqueue(destination, listOf(ready))
        val id = entry.folders().enqueue(destination, tree)
        val history = File(context.filesDir, "p051-history.txt")
        withTimeout(120_000) {
            while (true) {
                val preparation = db.folderUploadDao().get(id)!!
                val jobs = db.manualUploadDao().observeAll().first()
                history.appendText("${System.currentTimeMillis()} preparation=${preparation.state} staged=${db.folderUploadDao().entries(id).size} jobs=${jobs.map { "${it.relativePath ?: it.name}:${it.status}" }}\n")
                assertNotEquals(preparation.error, FolderUploadPreparation.FAILED, preparation.state)
                if (preparation.state == FolderUploadPreparation.COMPLETED && jobs.size == 3 && jobs.all { it.status == ManualUploadJob.COMPLETED }) {
                    assertEquals(setOf("one.jpg", "nested/two.jpg"), jobs.filter { it.operationId == id }.map { it.relativePath }.toSet())
                    assertEquals(2, preparation.fileCount)
                    assertTrue(db.folderUploadDao().entries(id).isEmpty())
                    break
                }
                delay(100)
            }
        }
        assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
        val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork("manual_library_upload").get()
        assertTrue(work.isNotEmpty())
        history.appendText("WorkManager=${work.map { "${it.state}:${it.runAttemptCount}" }}\n")
    }
}
