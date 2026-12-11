package dev.arohi.agent.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.CronFormatException
import dev.arohi.agent.agent.CronSchedule
import dev.arohi.agent.agent.cronSummary
import dev.arohi.agent.data.CronJob
import dev.arohi.agent.data.CronStore
import dev.arohi.agent.data.ScriptTask
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudLabel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudSwitchRow
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private const val MAX_NAME_CHARS = 60
private val NEXT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** The cron jobs: tasks that run by themselves on a schedule. Add, change, switch, run or remove one. */
@Composable
fun CronScreen(app: ArohiApp, onBack: () -> Unit) {
    val version by app.cron.changes.collectAsStateWithLifecycle()
    var jobs by remember { mutableStateOf<List<CronJob>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<CronJob?>(null) }
    var deleting by remember { mutableStateOf<CronJob?>(null) }

    LaunchedEffect(version) { jobs = app.cron.list() }

    HudScreen(tr("Cron Jobs", "ক্রন জব"), onBack) {
        Column(
            Modifier.weight(1f).fillMaxWidth().navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudLabel(tr("Tasks that run on a schedule", "সময়মতো নিজে চলা কাজ"), Modifier.weight(1f))
                HudIconButton(Icons.Rounded.Add, tr("New job", "নতুন জব"), { adding = true }, filled = true)
            }
            val shown = jobs
            when {
                shown == null -> Unit
                shown.isEmpty() -> EmptyHint(
                    tr(
                        "No cron jobs. Nothing runs by itself until you or the agent add one.",
                        "কোনো ক্রন জব নেই। আপনি বা এজেন্ট যোগ না করলে কিছুই নিজে চলবে না।",
                    ),
                )
                else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(shown, key = { it.id }) { job ->
                        CronCard(
                            job = job,
                            onEnabled = { on ->
                                app.scope.launch {
                                    try {
                                        app.cronScheduler.setEnabled(job.id, on)
                                    } catch (e: CronFormatException) {
                                        app.log.error("cron", "Job '${job.name}' has a bad schedule", e)
                                    }
                                }
                            },
                            onRun = { app.scope.launch { app.cronScheduler.runNow(job.id) } },
                            onEdit = { editing = job },
                            onDelete = { deleting = job },
                        )
                    }
                }
            }
        }
    }

    if (adding || editing != null) {
        CronDialog(
            job = editing,
            onSave = { job ->
                app.scope.launch {
                    try {
                        app.cronScheduler.save(job)
                    } catch (e: CronFormatException) {
                        app.log.error("cron", "Job '${job.name}' was not saved: bad schedule", e)
                    }
                }
            },
            onDismiss = {
                adding = false
                editing = null
            },
        )
    }
    deleting?.let { job ->
        ConfirmDialog(
            title = tr("Remove this job?", "এই জব মুছবেন?"),
            message = "${job.name}\n${job.schedule}",
            confirmText = tr("Remove", "মুছুন"),
            onConfirm = { app.scope.launch { app.cronScheduler.remove(job.id) } },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun CronCard(
    job: CronJob,
    onEnabled: (Boolean) -> Unit,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().glass(ChipShape, strength = 0.7f).padding(start = 14.dp, top = 12.dp, bottom = 6.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HudSwitchRow(job.name, job.enabled, onEnabled, description = "${job.schedule}  ·  ${kindLabel(job.kind)}")
        Text(
            cronSummary(job),
            style = MaterialTheme.typography.bodySmall,
            color = palette.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        job.lastRun?.let { lastRun ->
            Text(
                "${DateUtils.getRelativeTimeSpanString(lastRun)}: ${job.lastResult.orEmpty()}",
                style = MaterialTheme.typography.labelSmall,
                color = if (job.lastOk == false) palette.danger else palette.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                job.nextRun?.let { "${tr("Next", "পরের বার")}: ${DateUtils.getRelativeTimeSpanString(it)}" }
                    ?: tr("Switched off", "বন্ধ আছে"),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
            HudIconButton(Icons.Rounded.PlayArrow, tr("Run now", "এখনই চালান"), onRun, size = 36.dp)
            HudIconButton(Icons.Rounded.Edit, tr("Edit", "বদলান"), onEdit, size = 36.dp)
            HudIconButton(Icons.Rounded.Delete, tr("Remove", "মুছুন"), onDelete, size = 36.dp, tint = palette.danger)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CronDialog(job: CronJob?, onSave: (CronJob) -> Unit, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    val oldTask = remember(job) { job?.takeIf { it.kind == CronJob.SCRIPT }?.let { ScriptTask.decode(it.payload) } }
    var name by remember { mutableStateOf(job?.name.orEmpty()) }
    var schedule by remember { mutableStateOf(job?.schedule ?: "0 7 * * *") }
    var kind by remember { mutableStateOf(job?.kind ?: CronJob.AGENT) }
    var prompt by remember { mutableStateOf(job?.takeIf { it.kind != CronJob.SCRIPT }?.payload.orEmpty()) }
    var skill by remember { mutableStateOf(oldTask?.skill.orEmpty()) }
    var script by remember { mutableStateOf(oldTask?.script.orEmpty()) }
    var args by remember { mutableStateOf(oldTask?.args.orEmpty().joinToString(" ")) }

    val scheduleCheck = remember(schedule) { checkSchedule(schedule.trim()) }
    val taskReady = if (kind != CronJob.SCRIPT) prompt.isNotBlank() else skill.isNotBlank() && script.isNotBlank()

    HudDialog(
        title = if (job == null) tr("New cron job", "নতুন ক্রন জব") else tr("Edit cron job", "ক্রন জব বদলান"),
        onDismiss = onDismiss,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            HudButton(
                tr("Save", "সেভ"),
                onClick = {
                    val payload = if (kind != CronJob.SCRIPT) {
                        prompt.trim()
                    } else {
                        ScriptTask(skill.trim(), script.trim(), args.split(' ').filter { it.isNotBlank() }).encode()
                    }
                    onSave(
                        CronJob(
                            id = job?.id ?: CronStore.newId(),
                            name = name.trim(),
                            schedule = schedule.trim(),
                            kind = kind,
                            payload = payload,
                            enabled = job?.enabled ?: true,
                            nextRun = null,
                            lastRun = job?.lastRun,
                            lastOk = job?.lastOk,
                            lastResult = job?.lastResult,
                        ),
                    )
                    onDismiss()
                },
                primary = true,
                enabled = name.isNotBlank() && scheduleCheck.ok && taskReady,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HudTextField(name, { name = it.take(MAX_NAME_CHARS) }, Modifier.fillMaxWidth(), label = tr("Name", "নাম"))
            HudTextField(
                schedule,
                { schedule = it },
                Modifier.fillMaxWidth(),
                label = tr("Schedule: minute hour day month weekday", "সময়সূচি: মিনিট ঘণ্টা দিন মাস বার"),
                monospace = true,
            )
            Text(
                scheduleCheck.text,
                style = MaterialTheme.typography.labelSmall,
                color = if (scheduleCheck.ok) palette.secondary else palette.danger,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CronJob.KINDS.forEach { option -> HudChip(kindLabel(option), kind == option, { kind = option }) }
            }
            if (kind != CronJob.SCRIPT) {
                HudTextField(
                    prompt,
                    { prompt = it },
                    Modifier.fillMaxWidth(),
                    label = if (kind == CronJob.WORKER) {
                        tr("The worker's whole task", "ওয়ার্কারের পুরো কাজ")
                    } else {
                        tr("What to tell the agent", "এজেন্টকে কী বলা হবে")
                    },
                    singleLine = false,
                    minHeight = 96,
                )
            } else {
                HudTextField(skill, { skill = it }, Modifier.fillMaxWidth(), label = tr("Skill name", "স্কিলের নাম"))
                HudTextField(script, { script = it }, Modifier.fillMaxWidth(), label = tr("Script file", "স্ক্রিপ্ট ফাইল"), monospace = true)
                HudTextField(
                    args,
                    { args = it },
                    Modifier.fillMaxWidth(),
                    label = tr("Arguments, split by spaces (optional)", "আর্গুমেন্ট, স্পেস দিয়ে আলাদা (ঐচ্ছিক)"),
                    monospace = true,
                )
            }
        }
    }
}

private class ScheduleCheck(val ok: Boolean, val text: String)

private fun checkSchedule(schedule: String): ScheduleCheck = try {
    val next = CronSchedule.parse(schedule).next(ZonedDateTime.now())
    if (next == null) {
        ScheduleCheck(false, tr("This schedule never comes", "এই সময় কখনও আসবে না"))
    } else {
        ScheduleCheck(true, "${tr("Next run", "পরের বার")}: ${NEXT_TIME.format(next)}")
    }
} catch (e: CronFormatException) {
    ScheduleCheck(false, e.message ?: tr("Bad schedule", "সময়সূচি ভুল"))
}

private fun kindLabel(kind: String): String = when (kind) {
    CronJob.AGENT -> tr("Agent prompt", "এজেন্টকে নির্দেশ")
    CronJob.SCRIPT -> tr("Skill script", "স্কিল স্ক্রিপ্ট")
    CronJob.WORKER -> tr("Background worker", "ব্যাকগ্রাউন্ড ওয়ার্কার")
    else -> kind
}
