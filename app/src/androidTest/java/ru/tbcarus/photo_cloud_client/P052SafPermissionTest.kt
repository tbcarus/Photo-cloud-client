package ru.tbcarus.photo_cloud_client

import android.content.*
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.transfer.*

/** Запускается только на отдельном AVD. Между seed и verify нужен reboot: он убирает временный grant. */
@RunWith(AndroidJUnit4::class)
class P052SafPermissionTest {
    @Test fun persistedPermissionsAndConsumers() = runBlocking {
        // Режим теста и приложение выделенного AVD.
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("p052.live") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = EntryPointAccessors.fromApplication(context, P034EntryPoint::class.java)
        val db = entry.database()
        val resolver = context.contentResolver
        val tree = DocumentsContract.buildTreeDocumentUri("ru.tbcarus.photo_cloud_client.test.p051", "p051")
        val child = DocumentsContract.buildDocumentUriUsingTree(tree, "p051/one.jpg")
        val ready = DocumentsContract.buildDocumentUri("ru.tbcarus.photo_cloud_client.test.p051", "ready.jpg")
        fun has(uri: Uri) = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        fun readable(): Boolean = try { resolver.openInputStream(child)?.use { it.read() == 1 } == true }
            catch (_: SecurityException) { false }
        fun report(stage: String) {
            // Только счётчики и флаги, без приватных URI.
            android.util.Log.i("P052", "$stage persisted=${resolver.persistedUriPermissions.size} tree=${has(tree)} readable=${readable()}")
        }
        suspend fun grant() {
            val granted = CompletableDeferred<Unit>() // Ответ настоящего провайдера другого UID.
            context.sendOrderedBroadcast(Intent().setComponent(ComponentName("ru.tbcarus.photo_cloud_client.test",
                P051DocumentsProvider.GrantReceiver::class.java.name)).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
                null, object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) { granted.complete(Unit) }
                }, null, 0, null, null)
            withTimeout(30_000) { granted.await() }
            resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            resolver.takePersistableUriPermission(ready, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        when (args.getString("p052.stage")) {
            "seed" -> {
                require(db.folderUploadDao().get("p052") == null)
                grant()
                db.folderUploadDao().insert(FolderUploadPreparation("p052", "http://fixture/", "fixture",
                    tree.toString(), "root", 1, true, "Root", listOf(1), state = FolderUploadPreparation.PREPARING))
                db.folderUploadDao().start(FolderUploadEntry("p052", "p051", null, "root", null, null, null, true))
                db.backupSourceDao().insert(BackupSource(sourceUuid = "p052", treeUri = tree.toString(),
                    localName = "root", serverName = "root", serverRootFolderId = null, serverUrl = "http://fixture/",
                    accountId = "fixture", registrationState = RegistrationState.REGISTRATION_FAILED,
                    registrationError = "rejected", accessState = SourceAccess.AVAILABLE, createdAt = 1))
                assertTrue(has(tree)); assertTrue(readable())
                report("seed")
            }
            "verify" -> {
                assertTrue(has(tree)); assertTrue(readable())
                assertEquals(20, db.openHelper.readableDatabase.version)
                assertEquals(FolderUploadPreparation.PREPARING, db.folderUploadDao().get("p052")!!.state)
                // Журнал пережил reboot и принимает следующий checkpoint, не создавая заданий заново.
                val checkpoint = db.folderUploadDao().entries("p052").single()
                assertTrue(db.folderUploadDao().checkpoint(checkpoint.copy(prepared = true)))
                entry.library().select("first", listOf(tree))
                entry.library().select("second", listOf(child))
                val source = db.backupSourceDao().list("http://fixture/", "fixture").single()
                entry.sources().cancelFailed(source.id)
                entry.library().releaseSelection("first")
                assertTrue(has(tree)); assertTrue(readable())
                entry.library().releaseSelection("second")
                assertTrue(has(tree)); assertTrue(readable()) // Подготовка до первого файла ещё владеет деревом.
                entry.library().select("last", listOf(child))
                db.folderUploadDao().cancel("p052")
                db.folderUploadDao().clearFinished("p052", "http://fixture/", "fixture")
                report("before-last-cancel")
                entry.library().releaseSelection("last")
                entry.library().releaseSelection("last")
                assertFalse(has(tree)); assertFalse(readable())
                assertTrue(has(ready)) // Несвязанное право не затронуто.
                report("after-last-cancel")
            }
            "restore" -> {
                assertFalse(has(tree)); assertFalse(readable())
                grant()
                assertTrue(has(tree)); assertTrue(readable())
                report("restored")
            }
            "verify-restored" -> {
                assertTrue(has(tree)); assertTrue(readable())
                // После ухода экрана единственный владелец — отклонённая, но ещё повторяемая регистрация.
                val failed = db.backupSourceDao().insert(BackupSource(sourceUuid = "p052-restored", treeUri = tree.toString(),
                    localName = "root", serverName = "root", serverRootFolderId = null, serverUrl = "http://fixture/",
                    accountId = "fixture", registrationState = RegistrationState.REGISTRATION_FAILED,
                    registrationError = "rejected", accessState = SourceAccess.AVAILABLE, createdAt = 2))
                entry.library().select("cancel-before-queue", listOf(child))
                entry.library().releaseSelection("cancel-before-queue")
                assertTrue(has(tree)); assertTrue(readable())
                entry.sources().cancelFailed(failed)
                assertFalse(has(tree)); assertFalse(readable())
                // Повторная окончательная отмена безопасна и не удаляет документы.
                entry.library().releaseSelection("cancel-before-queue")
                entry.sources().cancelFailed(failed)
                assertTrue(has(ready))
                report("restored-then-cancelled")
            }
            else -> error("Неизвестный этап P052")
        }
    }
}
