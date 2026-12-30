package ru.tbcarus.photo_cloud_client

import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.tbcarus.photo_cloud_client.backup.BackupFileStatus
import ru.tbcarus.photo_cloud_client.backup.SourceActionResult
import ru.tbcarus.photo_cloud_client.media.*
import ru.tbcarus.photo_cloud_client.transfer.*
import java.io.File
import java.security.MessageDigest

/** Только отдельный AVD и стенд: реальные Hilt Workers, Room, MediaStore, SAF, HTTP и публикация Server. */
@RunWith(AndroidJUnit4::class)
class P034WorkManagerLiveTest {
    @Test fun allQueuesPublishThroughRealWorkManager() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("p034.live") == "1")
        val port = requireNotNull(args.getString("p034.port")).toInt()
        require(port != 8080)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        suspend fun prepare(file: String): Uri {
            val result = CompletableDeferred<Uri>()
            val intent = android.content.Intent().setComponent(android.content.ComponentName(
                "ru.tbcarus.photo_cloud_client.test", P034GrantReceiver::class.java.name)).putExtra("file", file)
                .addFlags(android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            context.sendOrderedBroadcast(intent, null, object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                    val uri = getResultExtras(false)?.getString("uri")
                    if (uri != null) result.complete(Uri.parse(uri))
                    else result.completeExceptionally(IllegalStateException("Тестовый SAF provider не выдал URI"))
                }
            }, null, 0, null, null)
            return withTimeout(30_000) { result.await() }
        }
        val entry = EntryPointAccessors.fromApplication(context, P034EntryPoint::class.java)
        val db = entry.database()
        require(db.manualUploadDao().observeAll().first().isEmpty()) { "Нужен чистый тестовый AVD" }
        entry.pause().setPaused(true)
        entry.preferences().saveConnection("10.0.2.2", port.toString())
        entry.baseUrl().reload()
        entry.auth().saveTokens(entry.auth().login("p034@test.local", "pass1").getOrThrow())
        val token = entry.auth().getTokens()!!.accessToken
        val http = OkHttpClient()
        fun get(path: String, post: Boolean = false): ByteArray = http.newCall(Request.Builder()
            .url("http://10.0.2.2:$port/$path").header("Authorization", "Bearer $token")
            .apply { if (post) post(ByteArray(0).toRequestBody()) }.build()).execute().use {
            assertEquals(path, 200, it.code); it.body!!.bytes()
        }
        val root = JsonParser.parseString(String(get("api/v1/folders/root"))).asJsonObject.get("id").asLong
        val expected = linkedMapOf<String, File>()
        context.contentResolver.delete(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "relative_path = ? AND _display_name LIKE ?", arrayOf("Movies/P034/", "p034-%"))
        fun seed(name: String, size: Int, salt: Int): Uri {
            val bytes = ByteArray(size) { ((it + salt) % 251).toByte() }
            byteArrayOf(0, 0, 0, 24).copyInto(bytes)
            "ftypisom".toByteArray().copyInto(bytes, 4)
            byteArrayOf(0, 0, 0, 0).copyInto(bytes, 12)
            "isomiso2".toByteArray().copyInto(bytes, 16)
            expected[name] = File(context.filesDir, name).apply { writeBytes(bytes) }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })!!
            context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        }
        fun checksum(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val cameraUris = listOf(seed("p034-camera1.mp4", 51 * 1024 * 1024, 1), seed("p034-camera2.mp4", 8192, 2))
        cameraUris.forEach { uri ->
            context.contentResolver.query(uri, arrayOf("_display_name", "_size", "date_modified"), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                db.mediaFileDao().insert(MediaFile(ContentUris.parseId(uri), uri = uri.toString(), displayName = it.getString(0),
                    relativePath = "DCIM/Camera/", mimeType = "video/mp4", size = it.getLong(1), createdAt = 1,
                    lastModified = it.getLong(2) * 1000, checksum = checksum(expected.getValue(it.getString(0)).readBytes()),
                    status = MediaFileStatus.PENDING_UPLOAD, collection = MediaCollection.VIDEO))
            }
        }
        for (folder in listOf("saf1", "saf2")) {
            val tree = prepare(folder)
            assertEquals(SourceActionResult.Done, entry.sources().connect(tree, folder, "p034-$folder"))
            val document = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, "$folder/p034-$folder.mp4")
            expected["p034-$folder.mp4"] = File(context.filesDir, "p034-$folder.mp4").apply {
                context.contentResolver.openInputStream(document)!!.use { input -> outputStream().use { input.copyTo(it) } }
            }
        }
        val libraryUris = listOf("library1", "library2").map { file ->
            val uri = prepare(file)
            expected["p034-$file.mp4"] = File(context.filesDir, "p034-$file.mp4").apply {
                context.contentResolver.openInputStream(uri)!!.use { input -> outputStream().use { input.copyTo(it) } }
            }
            uri
        }
        // Барьер лишь собирает готовые штатные Workers; передачами управляет производственный допуск.
        val barrier = entry.admission().acquire(UploadQueue.LIBRARY, WorkBudget.UNLIMITED)!!
        try {
            entry.library().enqueue(UploadDestination(root, true), libraryUris)
            entry.pause().setPaused(false)
            entry.camera().signalUpload()
            entry.saf().signalResume()
            delay(10_000)
        } finally { barrier.release() }
        val history = File(context.filesDir, "p034-worker-history.txt")
        withTimeout(12 * 60_000L) {
            while (true) {
                val camera = cameraUris.map { db.mediaFileDao().getByUri(it.toString())!! }
                val manual = db.manualUploadDao().observeAll().first()
                val sources = db.backupSourceDao().list("http://10.0.2.2:$port/", "p034@test.local")
                val saf = sources.flatMap { db.backupTreeDao().files(it.id) }
                val sessions = db.uploadSessionDao().forAccount("http://10.0.2.2:$port/", "p034@test.local")
                history.appendText("${System.currentTimeMillis()} camera=${camera.map { it.status }} library=${manual.map { it.status }} saf=${saf.map { it.status }} sessions=${sessions.map { "${it.sourceKind}:${it.confirmedOffset}:${it.nextPollAt}" }}\n")
                if (camera.all { it.serverFileId != null } && manual.size == 2 && manual.all { it.status == ManualUploadJob.COMPLETED } &&
                    saf.size == 2 && saf.all { it.status == BackupFileStatus.SYNCED }) break
                delay(1_000)
            }
        }
        // На Server проверяем ID, дубли и каждый байт независимо от локального checksum.
        val folders = mutableListOf(root)
        val accountSources = db.backupSourceDao().list("http://10.0.2.2:$port/", "p034@test.local")
        folders += accountSources.map { it.serverRootFolderId!! }
        val cameraFolder = JsonParser.parseString(String(get("api/v1/folders/camera", post = true))).asJsonObject.get("id").asLong
        folders += cameraFolder
        val found = mutableMapOf<String, Long>()
        for (folder in folders.distinct()) {
            val listing = JsonParser.parseString(String(get("api/v1/files?folderId=$folder&page=0&size=100"))).asJsonObject
            assertFalse("Не весь список $folder", listing.get("hasNext").asBoolean)
            val items = listing.getAsJsonArray("items")
            requireNotNull(items) { listing.toString() }
            for (item in items) {
                val obj = item.asJsonObject
                val name = obj.get("name")?.asString ?: obj.get("originalFilename").asString
                if (name !in expected) continue
                val id = obj.get("id").asLong
                assertNull("Дубль $name", found.put(name, id))
                http.newCall(Request.Builder().url("http://10.0.2.2:$port/api/v1/files/$id/download")
                    .header("Authorization", "Bearer $token").build()).execute().use { download ->
                    assertEquals(200, download.code)
                    download.body!!.byteStream().buffered().use { remote ->
                        expected.getValue(name).inputStream().buffered().use { local ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = local.read(buffer)
                                if (count < 0) break
                                val actual = remote.readNBytes(count)
                                assertArrayEquals(name, buffer.copyOf(count), actual)
                            }
                            assertEquals(-1, remote.read())
                        }
                    }
                }
            }
        }
        assertEquals(expected.keys, found.keys)
        assertEquals(expected.size, found.values.toSet().size)
        history.appendText("VERIFIED ids=$found bytes=${expected.mapValues { it.value.length() }}\n")
    }
}
