package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.material3.MaterialTheme
import ru.tbcarus.photo_cloud_client.utils.Routes
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState

@Composable
fun BottomNavigationBar(
    items: List<BottomNavItem>,
    navController: NavHostController
) {
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStackEntry?.destination?.route
    val labelSize = if (LocalDensity.current.fontScale >= 1.5f) 10.sp else 12.sp

    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        items.forEach { item ->
            val selected = currentRoute == item.route || (item.route == Routes.Files && Routes.isActivity(currentRoute))
            NavigationBarItem(
                selected = selected,
                onClick = {
                    if (currentRoute != item.route) navController.navigateToTab(item.route)
                },
                icon = { Icon(item.icon, contentDescription = item.label) },
                label = { Text(item.label, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = labelSize, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = Color.White,
                    selectedTextColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudBlueDark,
                    indicatorColor = MaterialTheme.colorScheme.primary,
                    unselectedIconColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudGraphite,
                    unselectedTextColor = ru.tbcarus.photo_cloud_client.ui.theme.CloudGraphite
                )
            )
        }
    }
}

fun NavHostController.navigateToTab(route: String) {
    navigate(route) {
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        // Вкладка и индикатор backup всегда открывают сводку, а не сохранённые подробности.
        restoreState = route != Routes.Files
    }
}
