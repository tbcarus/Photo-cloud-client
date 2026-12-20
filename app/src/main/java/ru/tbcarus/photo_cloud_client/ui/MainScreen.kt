package ru.tbcarus.photo_cloud_client.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import android.app.Activity
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.material3.TextButton
import ru.tbcarus.photo_cloud_client.ui.screens.auth.AuthViewModel
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.compose.rememberNavController
import androidx.navigation.compose.currentBackStackEntryAsState
import ru.tbcarus.photo_cloud_client.ui.components.BottomNavigationBar
import ru.tbcarus.photo_cloud_client.ui.components.NavigationGraph
import ru.tbcarus.photo_cloud_client.ui.components.bottomNavItems
import ru.tbcarus.photo_cloud_client.ui.components.navigateToTab
import ru.tbcarus.photo_cloud_client.ui.screens.library.FilesColorScheme
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryExternalOpen
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryImageViewer
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryPdfViewer
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryVideoPlayer
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.network.NetworkViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.notifications.NotificationBell
import ru.tbcarus.photo_cloud_client.ui.screens.notifications.NotificationsViewModel
import ru.tbcarus.photo_cloud_client.utils.Routes
import ru.tbcarus.photo_cloud_client.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    networkViewModel: NetworkViewModel,
    libraryViewModel: LibraryViewModel,
    notificationsViewModel: NotificationsViewModel
) {
    DownloadDestinationHandler(libraryViewModel)
    val authViewModel: AuthViewModel = hiltViewModel()
    val network by networkViewModel.uiState.collectAsState()
    val auth by authViewModel.uiState.collectAsState()
    val start = startupDestination(network.initialized, network.configured, auth.isLoggedIn)
    if (start == null) {
        Text("Загрузка настроек…")
        return
    }
    // Вход и выход создают новый стек: Back не возвращает в прежнюю сессию.
    key(start) {
        MainContent(networkViewModel, libraryViewModel, notificationsViewModel, authViewModel, start)
    }
}

internal fun startupDestination(initialized: Boolean, configured: Boolean, loggedIn: Boolean): String? = when {
    !initialized -> null
    !configured -> Routes.Network
    !loggedIn -> Routes.Login
    else -> Routes.Library
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainContent(
    networkViewModel: NetworkViewModel,
    libraryViewModel: LibraryViewModel,
    notificationsViewModel: NotificationsViewModel,
    authViewModel: AuthViewModel,
    startDestination: String
) {
    val navController = rememberNavController()
    val currentEntry = navController.currentBackStackEntryAsState().value
    val currentRoute = currentEntry?.destination?.route
    val folderTitle = if (currentRoute == Routes.FolderDetails) {
        val folders: FolderBackupViewModel = hiltViewModel(currentEntry)
        val state by folders.uiState.collectAsState()
        state.sources.find { it.id == currentEntry.arguments?.getLong("sourceId") }?.localName ?: "Папка"
    } else null

    val snackbarHostState = remember { SnackbarHostState() }

    // Ручная передача идёт только при живом процессе: на время неё экран не гаснет на любой вкладке.
    val transfer by libraryViewModel.transferState.collectAsState()
    val view = LocalView.current
    DisposableEffect(transfer.isActive) {
        view.keepScreenOn = transfer.isActive
        onDispose { view.keepScreenOn = false }
    }

    if (currentRoute == Routes.Library || currentRoute == Routes.Settings || Routes.isActivity(currentRoute)) {
        DisposableEffect(view) {
            val window = (view.context as? Activity)?.window
            val controller = window?.let { WindowCompat.getInsetsController(it, view) }
            val previous = controller?.isAppearanceLightStatusBars
            controller?.isAppearanceLightStatusBars = true
            onDispose {
                if (previous != null) controller.isAppearanceLightStatusBars = previous
            }
        }
    }

    // Счётчик уведомлений опрашивается, только пока приложение на переднем плане.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> notificationsViewModel.onForeground()
                Lifecycle.Event.ON_STOP -> notificationsViewModel.onBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            notificationsViewModel.onBackground()
        }
    }

    // Переход из уведомления: Library открывает ресурс в «Доступно мне», если он относится к текущей сессии.
    val notifications by notificationsViewModel.uiState.collectAsState()
    val pendingOpen by notificationsViewModel.pendingOpen.collectAsState()
    LaunchedEffect(pendingOpen) {
        val target = pendingOpen ?: return@LaunchedEffect
        notificationsViewModel.consumeOpen(target)
        libraryViewModel.openSharedTarget(target)
        navController.navigateToTab(Routes.Library)
    }

    MaterialTheme(colorScheme = if (currentRoute == Routes.Library || currentRoute == Routes.Settings || Routes.isActivity(currentRoute)) FilesColorScheme else MaterialTheme.colorScheme) {
        Box {
            Scaffold(
                topBar = {
                    if (currentRoute != Routes.Library && currentRoute != Routes.Settings && currentRoute != Routes.Files) TopAppBar(
                        title = { Text(when (currentRoute) {
                            Routes.Settings, Routes.Files -> "PhotoCloud"
                            Routes.CameraActivity -> "Камера"
                            Routes.CameraAllFiles -> "Все файлы"
                            Routes.FolderActivity -> stringResource(R.string.connected_folders)
                            Routes.FolderDetails -> folderTitle ?: "Папка"
                            Routes.TransferActivity -> "Передачи"
                            Routes.TransferDetails -> "Подробности передачи"
                            else -> "Photo Cloud"
                        }) },
                        navigationIcon = {
                            if ((currentRoute in listOf(Routes.Network, Routes.Login, Routes.Notifications) || currentRoute in Routes.activityDetails) &&
                                currentRoute != startDestination) {
                                if (currentRoute in listOf(Routes.CameraActivity, Routes.CameraAllFiles, Routes.FolderActivity, Routes.FolderDetails, Routes.TransferActivity, Routes.TransferDetails)) {
                                    IconButton(onClick = { navController.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                                } else {
                                    TextButton(onClick = { navController.popBackStack() }) { Text("Назад") }
                                }
                            }
                        },
                        actions = {
                            if (startDestination == Routes.Login && currentRoute == Routes.Login) {
                                TextButton(onClick = { navController.navigate(Routes.Network) }) { Text("Сервер") }
                            }
                            // Только при входе в аккаунт и не на экране входа.
                            if (notifications.hasSession && currentRoute != Routes.Login && currentRoute != Routes.FolderDetails) {
                                NotificationBell(notifications.unreadCount) {
                                    navController.navigate(Routes.Notifications) { launchSingleTop = true }
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = if (currentRoute == Routes.Library || currentRoute == Routes.Settings || Routes.isActivity(currentRoute)) MaterialTheme.colorScheme.surface else Color(0xFFFF8A00),
                            titleContentColor = if (currentRoute == Routes.Library || currentRoute == Routes.Settings || Routes.isActivity(currentRoute)) MaterialTheme.colorScheme.onSurface else Color.White
                        )
                    )
                },
                bottomBar = {
                    if (startDestination == Routes.Library) {
                        BottomNavigationBar(items = bottomNavItems, navController = navController)
                    }
                },
                snackbarHost = { SnackbarHost(snackbarHostState) }
            ) { innerPadding  ->
                Box(modifier = Modifier.padding(innerPadding)) {
                    NavigationGraph(
                        navController = navController,
                        networkViewModel = networkViewModel,
                        libraryViewModel = libraryViewModel,
                        notificationsViewModel = notificationsViewModel,
                        authViewModel = authViewModel,
                        startDestination = startDestination
                    )
                }
            }
        // Полноэкранный просмотр поверх панелей приложения; Library под ним сохраняет папку, прокрутку и выделение.
        LibraryImageViewer(libraryViewModel)
        LibraryVideoPlayer(libraryViewModel)
        LibraryPdfViewer(libraryViewModel)
        LibraryExternalOpen(libraryViewModel)
        }
    }
}

/** Регистрация результата живёт вне стека вкладок и ключа текущей сессии. */
@Composable
private fun DownloadDestinationHandler(libraryViewModel: LibraryViewModel) {
    val transfer by libraryViewModel.transferState.collectAsState()
    var savingId by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<Long?>(null) }
    val createDocument = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        savingId?.let { libraryViewModel.saveDownload(it, uri) }
        savingId = null
    }
    LaunchedEffect(transfer, savingId) {
        val awaiting = transfer as? ru.tbcarus.photo_cloud_client.transfer.TransferState.AwaitingDestination ?: return@LaunchedEffect
        if (savingId != null) return@LaunchedEffect
        savingId = awaiting.id
        createDocument.launch(awaiting.fileName)
    }
}
