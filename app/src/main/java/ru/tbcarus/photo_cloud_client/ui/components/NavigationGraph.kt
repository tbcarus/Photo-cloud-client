package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.tbcarus.photo_cloud_client.ui.screens.activity.ActivityScreen
import ru.tbcarus.photo_cloud_client.ui.screens.library.ManualUploadPanel
import ru.tbcarus.photo_cloud_client.ui.screens.library.TransferPanel
import ru.tbcarus.photo_cloud_client.transfer.TransferState
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupSection
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderBackupViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderListScreen
import ru.tbcarus.photo_cloud_client.ui.screens.settings.FolderDetailScreen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import ru.tbcarus.photo_cloud_client.media.hasAnyMediaReadPermission
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import ru.tbcarus.photo_cloud_client.ui.screens.FilesScreen
import ru.tbcarus.photo_cloud_client.ui.screens.NetworkScreen
import ru.tbcarus.photo_cloud_client.ui.screens.ProfileScreen
import ru.tbcarus.photo_cloud_client.ui.screens.SettingsScreen
import ru.tbcarus.photo_cloud_client.ui.screens.auth.AuthViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.auth.AuthScreen
import ru.tbcarus.photo_cloud_client.ui.screens.files.FilesViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryScreen
import ru.tbcarus.photo_cloud_client.ui.screens.library.LibraryViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.network.NetworkViewModel
import ru.tbcarus.photo_cloud_client.ui.screens.notifications.NotificationsScreen
import ru.tbcarus.photo_cloud_client.ui.screens.notifications.NotificationsViewModel
import ru.tbcarus.photo_cloud_client.utils.Routes

@Composable
fun NavigationGraph(
    navController: NavHostController,
    networkViewModel: NetworkViewModel,
    libraryViewModel: LibraryViewModel,
    notificationsViewModel: NotificationsViewModel,
    authViewModel: AuthViewModel,
    startDestination: String
) {
    NavHost(navController, startDestination = startDestination) {
        composable(Routes.Network) { NetworkScreen(viewModel = networkViewModel) }
        composable(Routes.Login) { AuthScreen(viewModel = authViewModel) }
        composable(Routes.Settings) { SettingsScreen(
            onOpenNetwork = { navController.navigate(Routes.Network) },
            onOpenAccount = { navController.navigate(Routes.Login) },
            onOpenCamera = { navController.navigate(Routes.CameraActivity) },
            onOpenFolders = { navController.navigate(Routes.FolderActivity) },
            authViewModel = authViewModel
        ) }
        composable(Routes.Profile) { ProfileScreen() }
        composable(Routes.Library) {
            val activityViewModel: FilesViewModel = hiltViewModel()
            val activityState by activityViewModel.uiState.collectAsState()
            val context = LocalContext.current
            OnResumeEffect { activityViewModel.onMediaAccessChecked(context.hasAnyMediaReadPermission()) }
            LibraryScreen(
                viewModel = libraryViewModel,
                onOpenNetwork = { navController.navigate(Routes.Network) },
                onOpenLogin = { navController.navigate(Routes.Login) },
                backupState = activityState.backupState,
                onOpenActivity = { navController.navigateToTab(Routes.Files) },
                onOpenTransfers = {
                    navController.navigateToTab(Routes.Files)
                    navController.navigate(Routes.TransferActivity)
                }
            )
        }
        composable(Routes.Files) {
            val viewModel: FilesViewModel = hiltViewModel()
            val folders: FolderBackupViewModel = hiltViewModel()
            ActivityScreen(viewModel, folders, libraryViewModel,
                onCamera = { navController.navigate(Routes.CameraActivity) },
                onFolders = { navController.navigate(Routes.FolderActivity) },
                onTransfers = { navController.navigate(Routes.TransferActivity) })
        }
        composable(Routes.CameraActivity) {
            val viewModel: FilesViewModel = hiltViewModel()
            FilesScreen(viewModel = viewModel, onOpenSettings = { navController.navigateToTab(Routes.Settings) },
                onAllFiles = { navController.navigate(Routes.CameraAllFiles) })
        }
        composable(Routes.CameraAllFiles) { entry ->
            val cameraEntry = androidx.compose.runtime.remember(entry) { navController.getBackStackEntry(Routes.CameraActivity) }
            val viewModel: FilesViewModel = hiltViewModel(cameraEntry)
            FilesScreen(viewModel, { navController.navigateToTab(Routes.Settings) }, {}, allFiles = true)
        }
        composable(Routes.FolderActivity) {
            val folders: FolderBackupViewModel = hiltViewModel()
            FolderListScreen(folders) { navController.navigate("activity/folders/$it") }
        }
        composable(Routes.FolderDetails,
            arguments = listOf(androidx.navigation.navArgument("sourceId") { type = androidx.navigation.NavType.LongType })) { entry ->
            val folders: FolderBackupViewModel = hiltViewModel()
            FolderDetailScreen(folders, entry.arguments!!.getLong("sourceId")) { source ->
                libraryViewModel.openBackupSource(source)
                navController.navigateToTab(Routes.Library)
            }
        }
        composable(Routes.TransferActivity) {
            val operations by libraryViewModel.operations.collectAsState()
            ru.tbcarus.photo_cloud_client.ui.screens.activity.TransfersScreen(operations,
                onOpen = { navController.navigate("activity/transfers/${android.net.Uri.encode(it)}") },
                onClear = libraryViewModel::clearTransferHistory)
        }
        composable(Routes.TransferDetails) { entry ->
            ru.tbcarus.photo_cloud_client.ui.screens.activity.TransferDetailsScreen(
                entry.arguments?.getString("operationId").orEmpty(), libraryViewModel,
                onCloud = { navController.navigateToTab(Routes.Library) },
                onRemoved = { navController.popBackStack() })
        }
        composable(Routes.Notifications) {
            NotificationsScreen(
                viewModel = notificationsViewModel,
                onOpenLogin = { navController.navigate(Routes.Login) }
            )
        }
    }
}
