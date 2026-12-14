package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.SyncAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.vector.ImageVector
import ru.tbcarus.photo_cloud_client.utils.Routes

data class BottomNavItem(
    val label: String,
    val icon: ImageVector,
    val route: String
)

val bottomNavItems = listOf(
    BottomNavItem("Файлы", Icons.Default.Cloud, Routes.Library),
    BottomNavItem("Активность", Icons.Default.SyncAlt, Routes.Files),
    BottomNavItem("Настройки", Icons.Default.Settings, Routes.Settings)
)
