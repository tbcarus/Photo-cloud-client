package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.material3.MaterialTheme
import ru.tbcarus.photo_cloud_client.utils.Routes
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState

@Composable
fun BottomNavigationBar(
    items: List<BottomNavItem>,
    navController: NavHostController
) {
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStackEntry?.destination?.route

    NavigationBar(
        containerColor = if (currentRoute == Routes.Library || currentRoute == Routes.Settings || Routes.isActivity(currentRoute)) MaterialTheme.colorScheme.surface else Color(0xFF008AFF),
        contentColor = if (currentRoute == Routes.Library || currentRoute == Routes.Settings || Routes.isActivity(currentRoute)) MaterialTheme.colorScheme.onSurface else Color.White
    ) {
        items.forEach { item ->
            NavigationBarItem(
                selected = currentRoute == item.route || (item.route == Routes.Files && Routes.isActivity(currentRoute)),
                onClick = {
                    if (currentRoute != item.route) navController.navigateToTab(item.route)
                },
                icon = { Icon(item.icon, contentDescription = item.label) },
                label = { Text(item.label, fontSize = 10.sp) }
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
