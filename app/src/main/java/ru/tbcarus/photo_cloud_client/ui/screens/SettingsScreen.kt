package ru.tbcarus.photo_cloud_client.ui.screens

import android.Manifest
import androidx.compose.material3.*
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import ru.tbcarus.photo_cloud_client.core.server.BackupNetworkMode
import ru.tbcarus.photo_cloud_client.media.MediaAccess
import ru.tbcarus.photo_cloud_client.media.appSettingsIntent
import ru.tbcarus.photo_cloud_client.media.hasMediaLocationPermission
import ru.tbcarus.photo_cloud_client.media.isPermissionRequestBlocked
import ru.tbcarus.photo_cloud_client.media.mediaAccess
import ru.tbcarus.photo_cloud_client.media.mediaPermissionRequest
import ru.tbcarus.photo_cloud_client.media.mediaReadPermission
import ru.tbcarus.photo_cloud_client.media.videoAccess
import ru.tbcarus.photo_cloud_client.media.videoPermissionRequest
import ru.tbcarus.photo_cloud_client.media.videoReadPermission
import ru.tbcarus.photo_cloud_client.ui.components.OnResumeEffect
import ru.tbcarus.photo_cloud_client.ui.screens.settings.SettingsViewModel

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import ru.tbcarus.photo_cloud_client.R
import ru.tbcarus.photo_cloud_client.BuildConfig
import ru.tbcarus.photo_cloud_client.ui.screens.auth.AuthViewModel
import ru.tbcarus.photo_cloud_client.ui.components.ViewModeOptions
import ru.tbcarus.photo_cloud_client.ui.components.label
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode

/**
 * Настройки и запросы разрешений на медиа и геоданные.
 * Состояние не хранится: оно читается у Android при открытии экрана, после ответа на запрос
 * и при каждом возврате в приложение. Запросы — только по нажатию; отзыв — только в настройках Android.
 */
@Composable
fun SettingsScreen(
    onOpenNetwork: () -> Unit,
    onOpenAccount: () -> Unit,
    onOpenCamera: () -> Unit = {},
    onOpenFolders: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
    authViewModel: AuthViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    var photoAccess by remember { mutableStateOf(context.mediaAccess()) }
    var videoAccess by remember { mutableStateOf(context.videoAccess()) }
    val networkMode by viewModel.backupNetworkMode.collectAsState()
    // ACCESS_MEDIA_LOCATION проверяется только при полном доступе к фото.
    var locationGranted by remember {
        mutableStateOf(photoAccess == MediaAccess.FULL && context.hasMediaLocationPermission())
    }
    val photoRequest = remember { RequestTracker(mediaReadPermission) }
    val videoRequest = remember { RequestTracker(videoReadPermission) }
    val locationRequest = remember { RequestTracker(Manifest.permission.ACCESS_MEDIA_LOCATION) }

    fun refresh() {
        val previousAccess = photoAccess
        val previousVideoAccess = videoAccess
        val previousLocation = locationGranted
        photoAccess = context.mediaAccess()
        videoAccess = context.videoAccess()
        locationGranted = photoAccess == MediaAccess.FULL && context.hasMediaLocationPermission()
        // Смена разрешения (в том числе в настройках Android) начинает историю отказов заново.
        if (photoAccess != previousAccess) {
            photoRequest.reset()
        }
        if (videoAccess != previousVideoAccess) videoRequest.reset()
        if (photoAccess != previousAccess || videoAccess != previousVideoAccess) {
            viewModel.onMediaPermissionChanged(
                photoAccess == MediaAccess.FULL || videoAccess == MediaAccess.FULL
            )
        }
        if (locationGranted != previousLocation) locationRequest.reset()
    }

    val photoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refresh()
        photoRequest.onResult(photoAccess == MediaAccess.FULL, context.findActivity())
    }
    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refresh()
        locationRequest.onResult(locationGranted, context.findActivity())
    }
    val videoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refresh()
        videoRequest.onResult(videoAccess == MediaAccess.FULL, context.findActivity())
    }

    OnResumeEffect { refresh() }

    val account by authViewModel.uiState.collectAsState()
    val connection by viewModel.connection.collectAsState()
    val paused by viewModel.paused.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val error by viewModel.error.collectAsState()
    val libraryView by viewModel.libraryView.collectAsState()
    val cameraView by viewModel.cameraView.collectAsState()
    val phoneView by viewModel.phoneView.collectAsState()
    var logout by rememberSaveable { mutableStateOf(false) }
    val address = listOfNotNull(connection.first, connection.second).joinToString(":").ifBlank { "Адрес не задан" }
    val policy = if (networkMode == BackupNetworkMode.WIFI_ONLY) "Только Wi-Fi" else "Wi-Fi и мобильная сеть"
    SettingsSections(
        summaries = listOf(account.userEmail ?: "Вход в аккаунт", address,
            if (paused) stringResource(R.string.backup_paused) else policy,
            "Фото, видео и геоданные", "Представления файлов", "PhotoCloud ${BuildConfig.VERSION_NAME}")
    ) { section ->
        when (section) {
            0 -> {
                if (account.isLoggedIn) TextButton(onClick = { logout = true }, enabled = account.status != ru.tbcarus.photo_cloud_client.ui.components.ConnectionStatus.LOADING) { Text("Выйти") }
                else TextButton(onClick = onOpenAccount) { Text("Войти") }
            }
            1 -> {
                TextButton(onClick = onOpenNetwork) { Text("Изменить и проверить адрес") }
            }
            2 -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Приостановить резервное копирование", Modifier.weight(1f))
                    Switch(checked = paused, onCheckedChange = viewModel::setPaused, enabled = !saving)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                NetworkModeSection(networkMode, viewModel::setBackupNetworkMode)
                TextButton(onClick = onOpenCamera) { Text("Камера"); Icon(Icons.Default.ChevronRight, null) }
                TextButton(onClick = onOpenFolders) { Text(stringResource(R.string.connected_folders)); Icon(Icons.Default.ChevronRight, null) }
            }
            3 -> {
        PhotoAccessSection(
            access = photoAccess,
            blocked = photoRequest.blocked,
            onRequest = {
                photoRequest.beforeLaunch(context.findActivity())
                photoLauncher.launch(mediaPermissionRequest)
            },
            onOpenSettings = { context.startActivity(context.appSettingsIntent()) }
        )
        VideoAccessSection(
            access = videoAccess,
            blocked = videoRequest.blocked,
            onRequest = {
                videoRequest.beforeLaunch(context.findActivity())
                videoLauncher.launch(videoPermissionRequest)
            },
            onOpenSettings = { context.startActivity(context.appSettingsIntent()) }
        )
        MediaLocationSection(
            photoAccessGranted = photoAccess == MediaAccess.FULL,
            granted = locationGranted,
            blocked = locationRequest.blocked,
            onRequest = {
                locationRequest.beforeLaunch(context.findActivity())
                locationLauncher.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
            },
            onOpenSettings = { context.startActivity(context.appSettingsIntent()) }
        )

                TextButton(onClick = { context.startActivity(context.appSettingsIntent()) }) { Text("Настройки приложения в Android") }
            }
            4 -> {
                AppearanceChoice("Облачные папки", libraryView) { viewModel.selectView(it, 0) }
                AppearanceChoice("Папка Camera", cameraView) { viewModel.selectView(it, 1) }
                AppearanceChoice("Папки на телефоне", phoneView, gallery = false) { viewModel.selectView(it, 2) }
            }
            5 -> {
                Text("PhotoCloud", style = MaterialTheme.typography.titleMedium)
                Text("Версия ${BuildConfig.VERSION_NAME}")
                Text("Номер сборки ${BuildConfig.VERSION_CODE}")
            }
        }
    }
    if (logout) AlertDialog(onDismissRequest = { logout = false },
        title = { Text("Выйти из аккаунта?") },
        text = { Text("Передачи будут остановлены. Локальные очереди, история и настройки сохранятся.") },
        confirmButton = { TextButton(onClick = { logout = false; authViewModel.logout() }) { Text("Выйти") } },
        dismissButton = { TextButton(onClick = { logout = false }) { Text("Отмена") } })

}

@Composable
private fun VideoAccessSection(
    access: MediaAccess,
    blocked: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit
) {
    PermissionRow("Видео", accessLabel(access), if (access == MediaAccess.FULL) "Настройки" else if (blocked) "Настройки" else "Разрешить",
        if (access == MediaAccess.FULL || blocked) onOpenSettings else onRequest)
}

@Composable
private fun NetworkModeSection(mode: BackupNetworkMode, onSelect: (BackupNetworkMode) -> Unit) {
    SectionHeader(
        title = "Сеть для автоматического резервирования",
        description = "Автоматические копии — в выбранной сети. Ручная загрузка — в любой."
    )
    listOf(
        BackupNetworkMode.WIFI_ONLY to "Только Wi-Fi",
        BackupNetworkMode.WIFI_AND_MOBILE to "Wi-Fi и мобильная сеть"
    ).forEach { (option, label) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = mode == option, onClick = { onSelect(option) })
            Text(label)
        }
    }
}

@Composable
private fun PhotoAccessSection(
    access: MediaAccess,
    blocked: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit
) {
    PermissionRow("Фото", accessLabel(access), if (access == MediaAccess.FULL || blocked) "Настройки" else "Разрешить",
        if (access == MediaAccess.FULL || blocked) onOpenSettings else onRequest)
}

@Composable
private fun MediaLocationSection(
    photoAccessGranted: Boolean,
    granted: Boolean,
    blocked: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit
) {
    PermissionRow("Геоданные", when {
        !photoAccessGranted -> "Сначала разрешите фото"
        granted -> "Полный доступ"
        else -> "Нет доступа"
    }, if (granted || blocked) "Настройки" else "Разрешить",
        if (granted || blocked) onOpenSettings else onRequest, enabled = photoAccessGranted)
    Text("Разрешение позволяет сохранять GPS-координаты фотографий при резервном копировании",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private val PermissionActionStackWidth = 340.dp

private fun accessLabel(access: MediaAccess): String = when (access) {
    MediaAccess.FULL -> "Полный доступ"
    MediaAccess.PARTIAL -> "Частичный доступ"
    MediaAccess.NONE -> "Нет доступа"
}

@Composable
private fun PermissionRow(title: String, status: String, action: String, onAction: () -> Unit, enabled: Boolean = true) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val details: @Composable () -> Unit = {
            Column {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text(status, style = MaterialTheme.typography.bodySmall,
                    color = if (status == "Частичный доступ") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (maxWidth < PermissionActionStackWidth * androidx.compose.ui.platform.LocalDensity.current.fontScale) {
            Column { details(); TextButton(onClick = onAction, enabled = enabled) { Text(action) } }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { details() }
                TextButton(onClick = onAction, enabled = enabled) { Text(action) }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, description: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(Modifier.height(4.dp))
    Text(
        text = description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun GrantedButton(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Кнопка запроса; если Android перестал показывать диалог — переход в настройки приложения. */
@Composable
private fun RequestButton(text: String, blocked: Boolean, onRequest: () -> Unit, onOpenSettings: () -> Unit) {
    if (blocked) {
        Text(
            text = "Android больше не показывает запрос. Разрешите доступ в настройках приложения.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        TextButton(onClick = onOpenSettings) {
            Text("Открыть настройки приложения")
        }
    } else {
        TextButton(onClick = onRequest) {
            Text(text)
        }
    }
}

/**
 * История запросов одного разрешения в текущем сеансе экрана — не копия состояния разрешения:
 * нужна только чтобы отличить блокировку Android от первого отказа ([isPermissionRequestBlocked]).
 */
private class RequestTracker(private val permission: String) {
    var blocked by mutableStateOf(false)
        private set
    private var deniedBefore = false
    private var rationaleBeforeRequest = false

    fun beforeLaunch(activity: Activity?) {
        rationaleBeforeRequest = activity?.shouldShowRequestPermissionRationale(permission) ?: false
    }

    fun onResult(granted: Boolean, activity: Activity?) {
        if (granted) {
            reset()
            return
        }
        blocked = isPermissionRequestBlocked(
            granted = false,
            rationaleBeforeRequest = rationaleBeforeRequest,
            rationaleAfterRequest = activity?.shouldShowRequestPermissionRationale(permission) ?: false,
            deniedBefore = deniedBefore
        )
        deniedBefore = true
    }

    fun reset() {
        blocked = false
        deniedBefore = false
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
internal fun SettingsSections(summaries: List<String>, content: @Composable ColumnScope.(Int) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf<Int?>(null) }
    val scroll = rememberScrollState()
    val positions = remember { mutableMapOf<Int, Int>() }
    val titles = listOf("Аккаунт", "Сервер", "Резервное копирование", "Разрешения", "Внешний вид", "О приложении")
    val icons = listOf(Icons.Default.AccountCircle, Icons.Default.Dns, Icons.Default.CloudUpload,
        Icons.Default.Security, Icons.Default.GridView, Icons.Default.Info)
    LaunchedEffect(expanded) {
        expanded?.let { index ->
            withFrameNanos { }
            scroll.animateScrollTo(positions[index] ?: 0)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp)) {
        titles.forEachIndexed { index, title ->
            if (index > 0 && index % 2 == 0) Spacer(Modifier.height(16.dp))
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp)
                    .onGloballyPositioned { positions[index] = it.positionInParent().y.toInt() }) {
                Column {
                    Row(Modifier.fillMaxWidth().clickable { expanded = if (expanded == index) null else index }
                        .testTag("settings-section-$index").padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icons[index], null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleMedium)
                            Text(summaries[index], style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(if (expanded == index) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            if (expanded == index) "Свернуть" else "Раскрыть")
                    }
                    if (expanded == index) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .testTag("settings-content-$index"), verticalArrangement = Arrangement.spacedBy(8.dp)) { content(index) }
                }
            }
        }
    }
}

@Composable
private fun AppearanceChoice(title: String, mode: LibraryViewMode, gallery: Boolean = true, onSelect: (LibraryViewMode) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Text(title, style = MaterialTheme.typography.titleSmall)
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text(mode.label()) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            ViewModeOptions(mode, gallery) { expanded = false; onSelect(it) }
        }
    }
}
