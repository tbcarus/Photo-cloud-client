package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode

fun LibraryViewMode.label(): String = when (this) {
    LibraryViewMode.LIST -> "Список"
    LibraryViewMode.TILES_2 -> "Плитки 2"
    LibraryViewMode.TILES_3 -> "Плитки 3"
    LibraryViewMode.GALLERY -> "Галерея"
}

@Composable
fun ViewModeOptions(selectedMode: LibraryViewMode, gallery: Boolean = true, onSelect: (LibraryViewMode) -> Unit) {
    LibraryViewMode.entries.filter { gallery || it != LibraryViewMode.GALLERY }.forEach { mode ->
        DropdownMenuItem(text = { Text(mode.label()) },
            trailingIcon = { if (mode == selectedMode) Icon(Icons.Default.Check, null) },
            modifier = Modifier.semantics {
                selected = mode == selectedMode
                stateDescription = if (mode == selectedMode) "Выбрано" else "Не выбрано"
            }, onClick = { onSelect(mode) })
    }
}
