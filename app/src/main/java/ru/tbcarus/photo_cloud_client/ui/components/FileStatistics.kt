package ru.tbcarus.photo_cloud_client.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale

data class FileStatistic(val label: String, val value: Int, val error: Boolean = false)

@Composable
fun FileStatistics(values: List<FileStatistic>) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val formatter = NumberFormat.getIntegerInstance(Locale.forLanguageTag("ru"))
    BoxWithConstraints {
        val availableWidth = with(density) { maxWidth.roundToPx() }
        val compact = maxWidth < 300.dp * density.fontScale
        val pairs = values.chunked(2)
        val firstWidth = pairs.maxOfOrNull { pair ->
            textMeasurer.measure("${pair[0].label}: ${formatter.format(pair[0].value)}", style = MaterialTheme.typography.bodyMedium).size.width
        } ?: 0
        val secondWidth = pairs.filter { it.size == 2 }.maxOfOrNull { pair ->
            textMeasurer.measure("${pair[1].label}: ${formatter.format(pair[1].value)}", style = MaterialTheme.typography.bodyMedium).size.width
        } ?: 0
        val separatorWidth = with(density) { 21.dp.roundToPx() }
        val twoColumns = !compact && firstWidth + separatorWidth + secondWidth <= availableWidth
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            pairs.forEach { pair ->
                if (!twoColumns || pair.size != 2) {
                    pair.forEach { item -> StatisticText(item, formatter.format(item.value)) }
                } else {
                    Row {
                        StatisticText(pair[0], formatter.format(pair[0].value), Modifier.width(with(density) { firstWidth.toDp() }))
                        Spacer(Modifier.width(10.dp))
                        Text("│", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(10.dp))
                        StatisticText(pair[1], formatter.format(pair[1].value))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatisticText(item: FileStatistic, value: String, modifier: Modifier = Modifier) {
    Text("${item.label}: $value", color = if (item.error && item.value > 0) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, modifier = modifier)
}
