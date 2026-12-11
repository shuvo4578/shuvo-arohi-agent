package dev.arohi.agent.ui.screens

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.LogEntry
import dev.arohi.agent.data.UsageTotals
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudLabel
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudSliderRow
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

private const val LOG_LINES = 300
private const val MAX_KEEP_DAYS = 30
private const val WEEK_DAYS = 7

private enum class Period { TODAY, WEEK, ALL }

private class Usage(val total: UsageTotals, val byModel: List<Pair<String, UsageTotals>>)

/** Token use as the models reported it, and the app's own log lines. */
@Composable
fun MonitorScreen(app: ArohiApp, settings: AppSettings, onBack: () -> Unit) {
    val palette = LocalPalette.current
    val version by app.log.changes.collectAsStateWithLifecycle()
    var period by remember { mutableStateOf(Period.TODAY) }
    var usage by remember { mutableStateOf<Usage?>(null) }
    var lines by remember { mutableStateOf<List<LogEntry>?>(null) }
    var problemsOnly by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var keepDays by remember(settings.logRetentionDays) { mutableFloatStateOf(settings.logRetentionDays.toFloat()) }

    LaunchedEffect(version, period) {
        val since = since(period)
        usage = Usage(app.log.usageSince(since), app.log.usageByModel(since))
        lines = app.log.recent(LOG_LINES)
    }

    HudScreen(tr("Monitor & Logs", "মনিটর ও লগ"), onBack) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                HudPanel(tr("Tokens the models reported", "মডেল যত টোকেন জানিয়েছে")) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Period.entries.forEach { option -> HudChip(periodLabel(option), period == option, { period = option }) }
                    }
                    usage?.let { shown ->
                        UsageRow(tr("Total", "মোট"), shown.total)
                        shown.byModel.forEach { (model, totals) -> UsageRow(model, totals) }
                        if (shown.byModel.isEmpty()) {
                            Text(
                                tr("No use was reported in this time.", "এই সময়ে কোনো ব্যবহার জানানো হয়নি।"),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                            )
                        }
                    }
                }
            }
            item {
                HudPanel(tr("Logs", "লগ")) {
                    HudSliderRow(
                        title = tr("Keep log lines for", "লগ যত দিন রাখা হবে"),
                        value = keepDays,
                        range = 1f..MAX_KEEP_DAYS.toFloat(),
                        onValueChange = { keepDays = it.roundToInt().toFloat() },
                        valueText = tr("${keepDays.roundToInt()} days", "${keepDays.roundToInt()} দিন"),
                        onValueChangeFinished = {
                            val days = keepDays.roundToInt()
                            app.scope.launch {
                                app.settings.update { it.copy(logRetentionDays = days) }
                                app.log.prune(days)
                            }
                        },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HudChip(tr("All", "সব"), !problemsOnly, { problemsOnly = false })
                        HudChip(tr("Problems only", "শুধু সমস্যা"), problemsOnly, { problemsOnly = true })
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                            HudIconButton(
                                Icons.Rounded.Delete,
                                tr("Clear the logs", "লগ মুছুন"),
                                { clearing = true },
                                size = 36.dp,
                                tint = palette.danger,
                            )
                        }
                    }
                }
            }
            val shown = lines?.filter { !problemsOnly || it.level != AppLog.INFO }
            when {
                shown == null -> Unit
                shown.isEmpty() -> item { EmptyHint(tr("No log lines.", "কোনো লগ নেই।")) }
                else -> items(shown, key = { it.id }) { entry -> LogLine(entry) }
            }
        }
    }

    if (clearing) {
        ConfirmDialog(
            title = tr("Clear all log lines?", "সব লগ মুছবেন?"),
            message = tr("The token counts stay.", "টোকেনের হিসাব থেকে যাবে।"),
            confirmText = tr("Clear", "মুছুন"),
            onConfirm = { app.scope.launch { app.log.clearLogs() } },
            onDismiss = { clearing = false },
        )
    }
}

@Composable
private fun UsageRow(name: String, totals: UsageTotals) {
    val palette = LocalPalette.current
    Column {
        HudLabel(name, color = palette.secondary)
        Text(
            tr(
                "${totals.input} in  ·  ${totals.output} out  ·  ${totals.input + totals.output} together",
                "${totals.input} ভেতরে  ·  ${totals.output} বাইরে  ·  মোট ${totals.input + totals.output}",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = palette.onSurface,
        )
    }
}

@Composable
private fun LogLine(entry: LogEntry) {
    val palette = LocalPalette.current
    val color = when (entry.level) {
        AppLog.ERROR -> palette.danger
        AppLog.WARN -> palette.secondary
        else -> palette.onSurface
    }
    Column(Modifier.fillMaxWidth()) {
        Text(
            "${DateFormat.format("MM-dd HH:mm:ss", entry.time)}  ${entry.level}  ${entry.tag}",
            style = MaterialTheme.typography.labelSmall,
            color = palette.muted,
        )
        Text(entry.message, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = color)
    }
}

private fun since(period: Period): Long = when (period) {
    Period.TODAY -> LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    Period.WEEK -> System.currentTimeMillis() - WEEK_DAYS * AppLog.DAY_MILLIS
    Period.ALL -> 0
}

private fun periodLabel(period: Period): String = when (period) {
    Period.TODAY -> tr("Today", "আজ")
    Period.WEEK -> tr("7 days", "৭ দিন")
    Period.ALL -> tr("All time", "সব সময়")
}
