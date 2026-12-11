package dev.arohi.agent.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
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
import dev.arohi.agent.agent.MAX_WORKER_NAME_CHARS
import dev.arohi.agent.agent.WorkerException
import dev.arohi.agent.data.Worker
import dev.arohi.agent.data.WorkerKind
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudLabel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch

/** The background workers: what each one was asked, what the app measured it doing, and how it ended. */
@Composable
fun WorkersScreen(app: ArohiApp, onBack: () -> Unit) {
    val version by app.workers.changes.collectAsStateWithLifecycle()
    var workers by remember { mutableStateOf<List<Worker>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var stopping by remember { mutableStateOf<Worker?>(null) }
    var resuming by remember { mutableStateOf<Worker?>(null) }
    var removing by remember { mutableStateOf<Worker?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(version) { workers = app.workers.list() }

    HudScreen(tr("Workers", "ওয়ার্কার"), onBack) {
        Column(
            Modifier.weight(1f).fillMaxWidth().navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudLabel(tr("Helpers that work in the background", "পেছনে কাজ করা সহকারী"), Modifier.weight(1f))
                HudIconButton(Icons.Rounded.Add, tr("New worker", "নতুন ওয়ার্কার"), { adding = true }, filled = true)
            }
            val shown = workers
            when {
                shown == null -> Unit
                shown.isEmpty() -> EmptyHint(
                    tr(
                        "No workers. You or the agent can start one for a task that takes long.",
                        "কোনো ওয়ার্কার নেই। লম্বা কাজের জন্য আপনি বা এজেন্ট একটি চালু করতে পারেন।",
                    ),
                )
                else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(shown, key = { it.id }) { worker ->
                        WorkerCard(worker, onStop = { stopping = worker }, onResume = { resuming = worker }, onRemove = { removing = worker })
                    }
                }
            }
        }
    }

    if (adding) {
        WorkerDialog(
            onStart = { name, task, kind ->
                app.scope.launch {
                    try {
                        app.workerRunner.start(name, task, kind = kind)
                    } catch (e: WorkerException) {
                        problem = e.message
                    }
                }
            },
            onDismiss = { adding = false },
        )
    }
    resuming?.let { worker ->
        ConfirmDialog(
            title = tr("Continue this worker?", "এই ওয়ার্কার আবার চালাবেন?"),
            message = tr(
                "It continues from the last saved step, not from the start. A call that was running when the app stopped may have unknown effects; check it before retrying.\n${worker.name}\n${worker.prompt}",
                "কাজটি শেষ সংরক্ষিত ধাপ থেকে চলবে, শুরু থেকে নয়। অ্যাপ বন্ধ হওয়ার সময় কোনো কাজ চলছিল কি না এবং তার ফল কী হয়েছে, তা যাচাই করে তারপর এগোন।\n${worker.name}\n${worker.prompt}",
            ),
            confirmText = tr("Continue", "চালিয়ে যান"),
            onConfirm = {
                app.scope.launch {
                    try {
                        app.workerRunner.resume(worker.id, approved = true)
                    } catch (e: WorkerException) {
                        problem = e.message
                    }
                }
            },
            onDismiss = { resuming = null },
        )
    }
    stopping?.let { worker ->
        ConfirmDialog(
            title = tr("Stop this worker?", "এই ওয়ার্কার থামাবেন?"),
            message = tr("What it already changed stays changed.", "যা এর মধ্যে বদলেছে তা বদলানোই থাকবে।") + "\n${worker.name}",
            confirmText = tr("Stop", "থামান"),
            onConfirm = { app.scope.launch { app.workerRunner.stop(worker.id) } },
            onDismiss = { stopping = null },
        )
    }
    removing?.let { worker ->
        ConfirmDialog(
            title = tr("Remove this worker from the list?", "এই ওয়ার্কার তালিকা থেকে মুছবেন?"),
            message = worker.name,
            confirmText = tr("Remove", "মুছুন"),
            onConfirm = { app.scope.launch { app.workers.remove(worker.id) } },
            onDismiss = { removing = null },
        )
    }
    problem?.let { text ->
        HudDialog(
            title = tr("The worker did not start", "ওয়ার্কার চালু হয়নি"),
            onDismiss = { problem = null },
            buttons = { HudButton(tr("OK", "ঠিক আছে"), { problem = null }, primary = true) },
            accent = LocalPalette.current.danger,
        ) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = LocalPalette.current.onSurface)
        }
    }
}

@Composable
private fun WorkerCard(worker: Worker, onStop: () -> Unit, onResume: () -> Unit, onRemove: () -> Unit) {
    val palette = LocalPalette.current
    val running = worker.status == Worker.RUNNING
    Column(
        Modifier.fillMaxWidth().glass(ChipShape, strength = 0.7f).padding(start = 14.dp, top = 12.dp, bottom = 8.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                Text(worker.name, style = MaterialTheme.typography.titleSmall, color = palette.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${kindLabel(worker.kind)}  ·  ${statusLabel(worker.status)}  ·  " +
                        DateUtils.getRelativeTimeSpanString(worker.finished ?: worker.created),
                    style = MaterialTheme.typography.labelSmall,
                    color = when (worker.status) {
                        Worker.RUNNING -> palette.primary
                        Worker.INTERRUPTED -> palette.muted
                        Worker.FINISHED -> palette.secondary
                        else -> palette.danger
                    },
                )
            }
            if (running) {
                HudIconButton(Icons.Rounded.Stop, tr("Stop", "থামান"), onStop, size = 36.dp, tint = palette.danger)
            } else {
                if (worker.status == Worker.INTERRUPTED) {
                    HudIconButton(Icons.Rounded.PlayArrow, tr("Resume", "আবার চালান"), onResume, size = 36.dp)
                }
                HudIconButton(Icons.Rounded.Delete, tr("Remove", "মুছুন"), onRemove, size = 36.dp, tint = palette.danger)
            }
        }
        Text(worker.prompt, style = MaterialTheme.typography.bodySmall, color = palette.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Text(
            "${tr("Steps the app measured", "অ্যাপ যা মেপে দেখেছে")}: " +
                "${worker.counts.passed} ${tr("proven done", "প্রমাণসহ হয়েছে")}, " +
                "${worker.counts.unverified} ${tr("not proven", "প্রমাণ নেই")}, " +
                "${worker.counts.failed} ${tr("failed", "হয়নি")}",
            style = MaterialTheme.typography.labelSmall,
            color = if (worker.counts.failed > 0 || worker.counts.unverified > 0) palette.danger else palette.secondary,
        )
        if (running && worker.activity.isNotEmpty()) {
            Text(
                "${tr("Last step", "শেষ ধাপ")}: ${worker.activity}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (worker.result.isNotEmpty()) {
            val heading = if (worker.status == Worker.FINISHED) {
                tr("The worker's own report (not checked)", "ওয়ার্কারের নিজের রিপোর্ট (যাচাই করা নয়)")
            } else {
                tr("Why it ended", "কেন শেষ হলো")
            }
            Text("$heading:", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            Text(worker.result, style = MaterialTheme.typography.bodySmall, color = palette.onSurface, maxLines = 12, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun WorkerDialog(onStart: (String, String, WorkerKind) -> Unit, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    var name by remember { mutableStateOf("") }
    var task by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(WorkerKind.GENERAL) }

    HudDialog(
        title = tr("New worker", "নতুন ওয়ার্কার"),
        onDismiss = onDismiss,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            HudButton(
                tr("Start", "চালু করুন"),
                onClick = {
                    onStart(name.trim(), task.trim(), kind)
                    onDismiss()
                },
                primary = true,
                enabled = name.isNotBlank() && task.isNotBlank(),
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HudTextField(name, { name = it.take(MAX_WORKER_NAME_CHARS) }, Modifier.fillMaxWidth(), label = tr("Name", "নাম"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkerKind.entries.forEach { entry ->
                    HudChip(
                        text = kindLabel(entry),
                        selected = kind == entry,
                        onClick = { kind = entry },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            HudTextField(
                task,
                { task = it },
                Modifier.fillMaxWidth(),
                label = tr("The whole task, with every detail", "পুরো কাজ, সব খুঁটিনাটিসহ"),
                singleLine = false,
                minHeight = 120,
            )
        }
    }
}

/** The name of a worker kind in the user's language. */
internal fun kindLabel(kind: WorkerKind): String = when (kind) {
    WorkerKind.GENERAL -> tr("General", "সাধারণ")
    WorkerKind.CODING -> tr("Coding", "কোডিং")
    WorkerKind.RESEARCH -> tr("Search & research", "সার্চ ও রিসার্চ")
}

private fun statusLabel(status: String): String = when (status) {
    Worker.RUNNING -> tr("Running", "চলছে")
    Worker.INTERRUPTED -> tr("Interrupted · can continue", "বন্ধ হয়েছিল · চালিয়ে যাওয়া যাবে")
    Worker.FINISHED -> tr("Ended with a report", "রিপোর্ট দিয়ে শেষ হয়েছে")
    Worker.FAILED -> tr("Failed", "ব্যর্থ")
    Worker.STOPPED -> tr("Stopped", "থামানো হয়েছে")
    else -> status
}
