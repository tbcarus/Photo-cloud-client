package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.graphics.Bitmap
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.material.icons.automirrored.filled.ViewList
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhoneScreen(viewModel: PhoneViewModel = androidx.hilt.navigation.compose.hiltViewModel()) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var revision by remember { mutableIntStateOf(0) }
    var media by remember { mutableStateOf<List<PhoneMedia>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var full by remember { mutableStateOf(fullPhoneAccess(context)) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var viewer by remember { mutableStateOf<PhoneMedia?>(null) }
    val grid = rememberLazyGridState()
    val upload by viewModel.state.collectAsState()
    val mode by viewModel.folderViewMode.collectAsState(initial = LibraryViewMode.DEFAULT)
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(upload.message) {
        upload.message?.let {
            selected = arrayListOf()
            try { snackbar.showSnackbar(it, duration = SnackbarDuration.Short) }
            finally { viewModel.consumeMessage() }
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { revision++ }
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!asked && !fullPhoneAccess(context)) { asked = true; permissions.launch(phonePermissions()) }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision) {
        loading = true
        full = fullPhoneAccess(context)
        try {
            media = readPhoneMedia(context)
            selected = ArrayList(selected.filter { uri -> media.any { it.uri.toString() == uri } })
            error = null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { media = emptyList(); error = "Не удалось прочитать медиатеку" }
        loading = false
    }
    val files = remember(media, folder) { media.filter { it.folder == folder } }
    val folders = remember(media) { phoneFolders(media) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        // SAF grants закрепляются сразу: диалог назначения может пережить закрытие Activity.
        uris.forEach { uri -> runCatching { context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        viewModel.begin(uris)
    }
    BackHandler(folder != null || selected.isNotEmpty()) {
        if (selected.isNotEmpty()) selected = arrayListOf() else folder = null
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (folder != null) IconButton(onClick = { folder = null; selected = arrayListOf() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                Text(folder?.let { phoneFolderName(it, folders.keys.map { path -> path.substringBefore('/') }) } ?: "Медиапапки", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                IconButton(onClick = { picker.launch(arrayOf("image/*", "video/*")) }) { Icon(Icons.Default.FolderOpen, "Выбрать файлы через системный диалог") }
                if (folder == null) {
                    var views by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { views = true }) {
                            Icon(if (mode == LibraryViewMode.LIST) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView, "Представление медиапапок")
                        }
                        DropdownMenu(expanded = views, onDismissRequest = { views = false }) {
                            listOf(LibraryViewMode.LIST to "Список", LibraryViewMode.TILES_2 to "Плитки 2", LibraryViewMode.TILES_3 to "Плитки 3").forEach { (value, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = { views = false; viewModel.selectFolderView(value) },
                                    trailingIcon = { if (mode == value) Icon(Icons.Default.Check, "Выбрано") })
                            }
                        }
                    }
                }
                IconButton(onClick = { revision++ }) { Icon(Icons.Default.Refresh, "Обновить") }
            }
            if (!full) {
                Text("Доступ ограничен: показаны только доступные фото и видео.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { permissions.launch(phonePermissions()) }) { Text("Настроить доступ") }
                TextButton(onClick = {
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:${context.packageName}")))
                }) { Text("Разрешения в настройках Android") }
            }
            if (selected.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Выбрано: ${selected.size}", Modifier.weight(1f))
                TextButton(onClick = { selected = arrayListOf() }) { Text("Снять") }
                Button(onClick = { viewModel.begin(selected.map(android.net.Uri::parse)) }) { Text("Загрузить в облако") }
            }
            error?.let { Text(it) }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!loading && (if (folder == null) media.isEmpty() else files.isEmpty())) Text("Нет доступных фото и видео")
            if (folder == null) {
                val entries = folders.entries.toList()
                val volumes = folders.keys.map { it.substringBefore('/') }
                if (mode == LibraryViewMode.LIST) LazyColumn(Modifier.testTag("phone-folders-list")) {
                    items(entries, key = { it.key }) { (path, content) ->
                        FolderItemRow(phoneFolderName(path, volumes), emptyList(), null, null,
                            { folder = path; selected = arrayListOf() }, null,
                            "${phoneFileCount(content.size)} • ${phoneFolderPath(path, folders.keys)}") {
                            PhoneThumbnail(content.first(), Modifier.size(48.dp), folderCover = true)
                        }
                    }
                } else LazyVerticalGrid(columns = GridCells.Fixed(mode.columns), modifier = Modifier.testTag("phone-folders-${mode.columns}"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(entries, key = { it.key }) { (path, content) ->
                        LibraryTile(name = phoneFolderName(path, volumes), actions = emptyList(), selected = null,
                            onClick = { folder = path; selected = arrayListOf() }, onLongClick = null,
                            subtitle = "${phoneFileCount(content.size)}\n${phoneFolderPath(path, folders.keys)}") {
                            PhoneThumbnail(content.first(), Modifier.fillMaxSize(), folderCover = true)
                        }
                    }
                }
            } else {
                LazyVerticalGrid(columns = GridCells.Fixed(4), state = grid, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    items(files, key = { it.uri.toString() }) { file ->
                        val uri = file.uri.toString()
                        fun toggle() { selected = ArrayList(if (uri in selected) selected - uri else selected + uri) }
                        GalleryTile(name = file.name, media = true, video = file.video, actions = emptyList(),
                            selected = if (selected.isEmpty()) null else uri in selected,
                            onClick = { if (selected.isEmpty()) viewer = file else toggle() }, onLongClick = { toggle() }) {
                            PhoneThumbnail(file, Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp).testTag("phone-snackbar"))
    }
    PhoneUploadDialog(viewModel)
    viewer?.let { file ->
        Dialog(onDismissRequest = { viewer = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Box {
                    if (file.video) LocalVideo(file) else LocalImage(file)
                    IconButton(onClick = { viewer = null }, modifier = Modifier.align(Alignment.TopEnd)) { Icon(Icons.Default.Close, "Закрыть") }
                }
            }
        }
    }
}

@Composable
private fun LocalImage(file: PhoneMedia) {
    val context = LocalContext.current
    var failed by remember(file.uri) { mutableStateOf(false) }
    val image by produceState<ru.tbcarus.photo_cloud_client.library.original.ViewerImage.Shown?>(null, file.uri) {
        value = withContext(Dispatchers.IO) {
            try {
                val bitmap = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver, file.uri)) { decoder, info, _ ->
                    val max = maxOf(context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels) * 2
                    val scale = minOf(1.0, max.toDouble() / maxOf(info.size.width, info.size.height))
                    decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt()))
                }
                ru.tbcarus.photo_cloud_client.library.original.ViewerImage.Shown(bitmap) { }
            } catch (_: Exception) { null }
        }
        failed = value == null
    }
    val current = image
    if (current != null) ZoomableImage(current) { }
    else if (failed) Text("Не удалось прочитать изображение. Проверьте доступ к файлу.")
    else CircularProgressIndicator()
}

@Composable
private fun PhoneThumbnail(file: PhoneMedia, modifier: Modifier, folderCover: Boolean = false) {
    val resolver = LocalContext.current.contentResolver
    val bitmap by produceState<Bitmap?>(null, file.uri) {
        value = withContext(Dispatchers.IO) { try { resolver.loadThumbnail(file.uri, Size(256, 256), null) } catch (_: Exception) { null } }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) Image(image.asImageBitmap(), file.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(if (folderCover) Icons.Default.Folder else if (file.video) Icons.Default.Movie else Icons.Default.Image,
            if (folderCover) "Папка без обложки" else file.name, modifier = Modifier.size(if (folderCover) 40.dp else 24.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun LocalVideo(file: PhoneMedia) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var failed by remember(file.uri) { mutableStateOf(false) }
    val player = remember(file.uri) { androidx.media3.exoplayer.ExoPlayer.Builder(context).build().apply {
        setMediaItem(androidx.media3.common.MediaItem.fromUri(file.uri)); prepare(); playWhenReady = true
    } }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { failed = true }
        }
        lifecycle.addObserver(observer)
        player.addListener(listener)
        onDispose { lifecycle.removeObserver(observer); player.removeListener(listener); player.release() }
    }
    if (failed) Text("Не удалось воспроизвести видео. Проверьте доступ к файлу и формат.")
    else AndroidView(factory = { androidx.media3.ui.PlayerView(it).apply { this.player = player } }, modifier = Modifier.fillMaxSize())
}

@Composable
internal fun PhoneUploadDialog(viewModel: PhoneViewModel) {
    val upload by viewModel.state.collectAsState()
    if (upload.uris.isNotEmpty()) AlertDialog(
        onDismissRequest = viewModel::close,
        title = { Text("Загрузить в облако • ${upload.uris.size}") },
        text = {
            Column {
                Text(upload.path.joinToString(" / ") { if (it.isRoot) "В облаке" else it.name })
                upload.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (upload.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (upload.path.size > 1) TextButton(onClick = { viewModel.navigate() }, enabled = !upload.busy) { Text("На уровень выше") }
                LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    items(upload.folders, key = { it.id }) { child ->
                        TextButton(onClick = { viewModel.navigate(child) }, enabled = !upload.busy) {
                            Icon(Icons.Default.Folder, null); Spacer(Modifier.width(8.dp)); Text(child.name)
                        }
                    }
                }
                if (upload.error != null) TextButton(onClick = { viewModel.begin(upload.uris) }) { Text("Повторить выбор") }
                if (upload.error != null && upload.path.isNotEmpty()) TextButton(onClick = { viewModel.navigate(root = true) }) { Text("Выбрать корень облака") }
            }
        },
        confirmButton = { TextButton(onClick = { viewModel.confirm() }, enabled = !upload.busy && upload.path.isNotEmpty() && upload.error == null) { Text("Загрузить сюда") } },
        dismissButton = { TextButton(onClick = viewModel::close, enabled = !upload.busy) { Text("Отмена") } }
    )
}
