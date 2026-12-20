package ru.tbcarus.photo_cloud_client.ui.screens.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun LibrarySections(phone: Boolean, onSelect: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        .clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
        .padding(3.dp).selectableGroup()) {
        listOf(false to "В облаке", true to "На телефоне").forEach { (local, label) ->
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(11.dp))
                .background(if (phone == local) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                .selectable(phone == local, role = Role.Tab) { onSelect(local) }, contentAlignment = Alignment.Center) {
                Text(label, style = MaterialTheme.typography.labelLarge,
                    color = if (phone == local) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun phoneRelativePath(folder: String) = folder.substringAfter('/', "").trim('/')

internal fun phoneVolumeLabel(volume: String, volumes: List<String>): String =
    if (volume == "external_primary" || volume == "external") "Внутренняя память"
    else {
        val removable = volumes.filter { it != "external_primary" && it != "external" }.distinct().sorted()
        if (removable.size <= 1) "Внешняя память" else "Внешняя память ${removable.indexOf(volume) + 1}"
    }

internal fun phoneFolderName(folder: String, volumes: List<String>): String =
    phoneRelativePath(folder).substringAfterLast('/').ifEmpty { phoneVolumeLabel(folder.substringBefore('/'), volumes) }

internal fun phoneFolderPath(folder: String, folders: Collection<String>): String {
    val relative = phoneRelativePath(folder)
    val samePath = folders.count { phoneRelativePath(it) == relative } > 1
    val volume = phoneVolumeLabel(folder.substringBefore('/'), folders.map { it.substringBefore('/') })
    return if (relative.isEmpty()) volume else if (samePath) "$volume • $relative" else relative
}

internal fun phoneFolderShortPath(folder: String, folders: Collection<String>): String {
    val relative = phoneRelativePath(folder)
    if (relative.isEmpty()) return phoneFolderPath(folder, folders)
    val parts = relative.split('/')
    val others = folders.filter { it != folder }
    val suffix = (1..parts.size).map { count -> parts.takeLast(count).joinToString("/") }
        .firstOrNull { candidate -> others.none {
            val path = phoneRelativePath(it)
            path == candidate || path.endsWith("/$candidate")
        } } ?: relative
    val prefix = if (suffix == relative) "" else "…/"
    val sameRelative = others.any { phoneRelativePath(it) == relative }
    val volume = if (sameRelative) phoneVolumeLabel(folder.substringBefore('/'), folders.map { it.substringBefore('/') }) + " • " else ""
    return volume + prefix + suffix
}

internal fun phoneFileCount(count: Int): String {
    val noun = when {
        count % 100 in 11..14 -> "файлов"
        count % 10 == 1 -> "файл"
        count % 10 in 2..4 -> "файла"
        else -> "файлов"
    }
    return "$count $noun"
}
