package dev.arohi.agent.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Undo
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.LedgerStep
import dev.arohi.agent.agent.LedgerTask
import dev.arohi.agent.agent.StepState
import dev.arohi.agent.agent.TaskState
import dev.arohi.agent.agent.ProjectedDiff
import dev.arohi.agent.agent.ProjectedRun
import dev.arohi.agent.agent.RunKind
import dev.arohi.agent.agent.RunState
import dev.arohi.agent.agent.TimelineEntry
import dev.arohi.agent.agent.buildTimeline
import dev.arohi.agent.agent.projectRun
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.chat.ChatMessage
import dev.arohi.agent.chat.LinkState
import dev.arohi.agent.chat.MessagePart
import dev.arohi.agent.chat.Role
import dev.arohi.agent.chat.splitArtifacts
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.Appearance
import dev.arohi.agent.data.ChatMode
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.HudCopyButton
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.orb.ArohiOrb
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch

/** The main screen: the orb fills the background and the conversation floats over it. */
@Composable
fun ChatScreen(app: ArohiApp, appearance: Appearance, onMenu: () -> Unit) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    val agent = app.agent
    val messages by app.chat.messages.collectAsStateWithLifecycle()
    val state by agent.state.collectAsStateWithLifecycle()
    val level by agent.level.collectAsStateWithLifecycle()
    val link by agent.link.collectAsStateWithLifecycle()
    val model by agent.activeModel.collectAsStateWithLifecycle()
    val micOn by agent.micOn.collectAsStateWithLifecycle()
    val managerBusy by app.manager.busy.collectAsStateWithLifecycle()
    val ledgerChange by app.ledger.changes.collectAsStateWithLifecycle()
    val eventChange by app.runEventChanges.collectAsStateWithLifecycle()
    var measuredRuns by remember { mutableStateOf(emptyList<ProjectedRun>()) }
    LaunchedEffect(eventChange) {
        measuredRuns = app.runEvents.recent(CARD_RUNS * 2).map { (run, events) -> projectRun(run, events) }
    }
    val settings by app.settings.settings.collectAsStateWithLifecycle(AppSettings())
    val managerMode = settings.chatMode == ChatMode.MANAGER
    // Rewind is conversation-only: the chosen message waits in the composer until it is sent.
    var rewindId by rememberSaveable { mutableStateOf(0L) }
    var rewindText by rememberSaveable { mutableStateOf("") }
    var rewindTime by rememberSaveable { mutableStateOf(0L) }
    var hiddenRunIds by rememberSaveable { mutableStateOf(emptySet<String>()) }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && !managerMode) agent.start(withMic = true)
    }
    val toggleMic = {
        if (!managerMode) {
            when {
                micOn -> agent.setMic(false)
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ->
                    agent.start(withMic = true)
                else -> askMic.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    val selectMode: (ChatMode) -> Unit = { selected ->
        if (selected != settings.chatMode) {
            if (agent.running) agent.stop()
            app.manager.stop()
            if (micOn) agent.setMic(false)
            app.scope.launch { app.settings.update { it.copy(chatMode = selected) } }
        }
    }

    // The orb steps back a little once there is a conversation to read.
    val orbAlpha by animateFloatAsState(if (messages.isEmpty()) 1f else 0.62f, tween(900), label = "orbAlpha")

    Box(Modifier.fillMaxSize().background(palette.background)) {
        ArohiOrb(
            design = appearance.orbDesign,
            palette = palette,
            state = state,
            level = level,
            modifier = Modifier.fillMaxSize().alpha(orbAlpha),
            speed = appearance.orbSpeed,
            glow = appearance.glowIntensity,
        )

        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            ModeSelector(managerMode = managerMode, onSelect = selectMode)
            TopBar(
                link = if (managerMode) LinkState.OFFLINE else link,
                model = if (managerMode) tr("TEXT MANAGER", "টেক্সট ম্যানেজার") else model,
                state = if (managerMode && managerBusy) AgentState.THINKING else state,
                onMenu = onMenu,
            )

            val listState = rememberLazyListState()
            val last = messages.lastOrNull()
            val currentTask = remember(ledgerChange) {
                app.ledger.currentTask()?.takeIf { it.state == TaskState.OPEN || it.state == TaskState.PROBLEMS }
            }
            val currentSteps = remember(ledgerChange, currentTask?.id) {
                app.ledger.stepsOf(currentTask?.id).takeLast(CARD_STEPS)
            }
            val showToolSteps = currentTask != null || currentSteps.any { it.state == StepState.RUNNING }
            // Events belong to this conversation only; old runs from an earlier session are hidden.
            val conversationStart = messages.firstOrNull()?.timeMillis ?: Long.MAX_VALUE
            val visibleRuns = remember(measuredRuns, conversationStart, hiddenRunIds) {
                measuredRuns
                    // Newest [CARD_RUNS] first, then shown in the order the work happened.
                    .take(CARD_RUNS)
                    // A voice run starts before its first message, so an active run is always shown.
                    .filter { it.updated >= conversationStart || it.state == RunState.RUNNING }
                    .filterNot { it.id in hiddenRunIds }
                    .filter { it.steps.isNotEmpty() || it.diffs.isNotEmpty() || it.state == RunState.RUNNING || it.state == RunState.FAILED }
                    .asReversed()
            }
            val showLedgerFallback = showToolSteps && visibleRuns.isEmpty()
            // Messages and measured work share one time-ordered feed, so logs move up with the chat.
            val timeline = remember(messages, visibleRuns) { buildTimeline(messages, visibleRuns) }
            val timelineSize = timeline.size + if (showLedgerFallback) 1 else 0
            LaunchedEffect(messages.size, last?.text?.length, ledgerChange, eventChange, timelineSize) {
                if (timelineSize > 0) listState.animateScrollToItem(timelineSize - 1)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (messages.isEmpty() && visibleRuns.isEmpty() && !showToolSteps) {
                    Text(
                        tr("Tap the mic or type to talk to Arohi", "আরোহীর সাথে কথা বলতে মাইক চাপুন বা লিখুন"),
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.muted,
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(timeline, key = {
                            when (it) {
                                is TimelineEntry.Message -> "message-${it.message.id}"
                                is TimelineEntry.Work -> "run-${it.run.id}"
                            }
                        }) { entry ->
                            when (entry) {
                                is TimelineEntry.Message -> {
                                    val message = entry.message
                                    MessageBubble(
                                        message,
                                        onRewind = if (message.role == Role.USER && !message.partial) {
                                            {
                                                rewindId = message.id
                                                rewindText = message.text
                                                rewindTime = message.timeMillis
                                            }
                                        } else null,
                                    )
                                }
                                is TimelineEntry.Work -> {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (entry.run.steps.isNotEmpty() || entry.run.state == RunState.RUNNING || entry.run.state == RunState.FAILED) {
                                            RunActivityCard(entry.run)
                                        }
                                        // Diffs remain separate cards in the same chronological work block.
                                        entry.run.diffs.forEach { diff -> DiffCard(diff) }
                                    }
                                }
                            }
                        }
                        if (showLedgerFallback) {
                            item(key = "inline-tool-steps") { ToolStepItem(currentTask, currentSteps) }
                        }
                    }
                }
            }

            InputBar(
                micOn = !managerMode && micOn,
                running = if (managerMode) managerBusy else state != AgentState.OFFLINE,
                showMic = !managerMode,
                seedText = rewindText,
                seedId = rewindId,
                notice = if (rewindId != 0L) {
                    tr(
                        "Sending replaces the chat from here. Files and memory are not restored.",
                        "এখান থেকে পাঠালে পরের কথোপকথন মুছে যাবে। ফাইল বা মেমোরি ফিরবে না।",
                    )
                } else null,
                onSend = { text ->
                    if (rewindId != 0L) {
                        val boundary = rewindId
                        // Runs measured from the rewound message onwards no longer belong to this chat.
                        hiddenRunIds = hiddenRunIds + measuredRuns.filter { it.created >= rewindTime }.map { it.id }
                        rewindId = 0L
                        rewindTime = 0L
                        if (managerMode) app.manager.rewindAndSend(boundary, text) else agent.rewindAndSend(boundary, text)
                    } else if (managerMode) {
                        app.manager.sendText(text)
                    } else {
                        agent.sendText(text)
                    }
                },
                onMic = toggleMic,
                onStop = if (managerMode) app.manager::stop else agent::stop,
            )
        }
    }
}

@Composable
private fun ModeSelector(managerMode: Boolean, onSelect: (ChatMode) -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .glass(ChipShape, strength = 0.55f).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf(ChatMode.VOICE to tr("VOICE", "ভয়েস"), ChatMode.MANAGER to tr("MANAGER · TEXT", "ম্যানেজার · টেক্সট"))
            .forEach { (mode, label) ->
                val selected = managerMode == (mode == ChatMode.MANAGER)
                Box(
                    Modifier.weight(1f).clip(ChipShape)
                        .background(if (selected) palette.primary.copy(alpha = 0.2f) else Color.Transparent)
                        .clickable { onSelect(mode) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = if (selected) palette.primary else palette.muted, style = MaterialTheme.typography.labelMedium)
                }
            }
    }
}

@Composable
private fun TopBar(link: LinkState, model: String, state: AgentState, onMenu: () -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HudIconButton(Icons.Rounded.Menu, tr("Menu", "মেনু"), onMenu, size = 42.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("AROHI", style = MaterialTheme.typography.titleLarge, color = palette.onSurface)
            Text(stateText(state), style = MaterialTheme.typography.labelSmall, color = palette.primary)
        }
        val (dot, text) = when (link) {
            LinkState.CONNECTED -> palette.primary to model.ifEmpty { tr("online", "অনলাইন") }
            LinkState.CONNECTING -> palette.secondary to tr("connecting", "সংযোগ হচ্ছে")
            LinkState.RECONNECTING -> palette.secondary to tr("reconnecting", "আবার সংযোগ হচ্ছে")
            LinkState.OFFLINE -> palette.muted to tr("offline", "অফলাইন")
        }
        Row(
            Modifier.widthIn(max = 190.dp).glass(ChipShape, accent = dot, strength = 0.7f)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusDot(dot, pulsing = link == LinkState.CONNECTING || link == LinkState.RECONNECTING)
            Spacer(Modifier.width(8.dp))
            Text(
                text.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = dot,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StatusDot(color: Color, pulsing: Boolean) {
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "dot")
        val value by transition.animateFloat(0.25f, 1f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "dotAlpha")
        value
    } else {
        1f
    }
    Box(Modifier.size(7.dp).alpha(alpha).clip(CircleShape).background(color))
}

/** The agent's state as the short label shown in the top bar and in the notification. */
fun stateText(state: AgentState): String = when (state) {
    AgentState.OFFLINE -> tr("STANDBY", "স্ট্যান্ডবাই")
    AgentState.IDLE -> tr("READY", "প্রস্তুত")
    AgentState.CONNECTING -> tr("LINKING", "সংযোগ হচ্ছে")
    AgentState.LISTENING -> tr("LISTENING", "শুনছি")
    AgentState.THINKING -> tr("THINKING", "ভাবছি")
    AgentState.SPEAKING -> tr("SPEAKING", "বলছি")
}

@Composable
private fun MessageBubble(message: ChatMessage, onRewind: (() -> Unit)? = null) {
    val palette = LocalPalette.current
    if (message.role == Role.SYSTEM) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                message.text,
                modifier = Modifier.glass(ChipShape, accent = palette.muted, strength = 0.6f)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
        }
        return
    }
    val isUser = message.role == Role.USER
    val accent = if (isUser) palette.secondary else palette.primary
    val horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    Box(Modifier.fillMaxWidth(), contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            horizontalAlignment = horizontalAlignment,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(
                Modifier.widthIn(max = 320.dp).glass(accent = accent, strength = if (isUser) 0.9f else 0.6f)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    (if (isUser) tr("YOU", "আপনি") else "AROHI") + if (message.spoken) "  ◦  " + tr("VOICE", "ভয়েস") else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                )
                Spacer(Modifier.size(4.dp))
                val parts = remember(message.text, message.partial, message.role) {
                    if (message.role == Role.AGENT && !message.partial) splitArtifacts(message.text) else listOf(MessagePart.Text(message.text))
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    parts.forEachIndexed { index, part ->
                        when (part) {
                            is MessagePart.Text -> if (part.text.isNotBlank()) {
                                SelectionContainer {
                                    Text(
                                        part.text + if (message.partial && index == parts.lastIndex) " ▍" else "",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = palette.onSurface,
                                    )
                                }
                            }
                            is MessagePart.Code -> CodeArtifactCard(part)
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                HudCopyButton(
                    label = tr("Copy message", "মেসেজ কপি"),
                    value = message.text,
                    tint = palette.muted,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                if (onRewind != null) {
                    HudIconButton(
                        Icons.Rounded.Undo,
                        tr("Rewind to here", "এখান থেকে আবার"),
                        onRewind,
                        size = 28.dp,
                        tint = palette.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeArtifactCard(artifact: MessagePart.Code) {
    val palette = LocalPalette.current
    var expanded by remember(artifact) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().glass(ChipShape, accent = palette.muted, strength = 0.55f)
            .clickable { expanded = !expanded }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                artifact.language.ifBlank { tr("Code artifact", "কোড আর্টিফ্যাক্ট") },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = palette.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                tr("${artifact.lines} lines", "${artifact.lines} লাইন"),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
            Text(if (expanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium, color = palette.muted)
        }
        SelectionContainer {
            Text(
                artifact.code,
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                style = MaterialTheme.typography.bodySmall,
                color = palette.onSurface,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded) {
            HudCopyButton(
                label = tr("Copy code", "কোড কপি"),
                value = artifact.code,
                tint = palette.muted,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

/** Shows the app-measured task and recent tool steps as an item in the conversation timeline. */
@Composable
private fun ToolStepItem(task: LedgerTask?, steps: List<LedgerStep>) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(vertical = 2.dp)
            .glass(accent = palette.muted, strength = 0.6f)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        if (task != null) {
            Text(
                task.title,
                style = MaterialTheme.typography.labelMedium,
                color = palette.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        steps.forEach { step ->
            val (mark, color) = when (step.state) {
                StepState.RUNNING -> tr("running", "চলছে") to palette.primary
                StepState.SUCCEEDED -> tr("done, checked", "হয়েছে, যাচাই করা") to palette.secondary
                StepState.FAILED -> tr("failed", "হয়নি") to palette.danger
                StepState.UNVERIFIED -> tr("not checked", "যাচাই হয়নি") to palette.muted
            }
            Text(
                "${step.label}  ◦  $mark" + if (step.state == StepState.FAILED) ": ${step.detail}" else "",
                style = MaterialTheme.typography.bodySmall,
                color = color,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val CARD_STEPS = 4
private const val CARD_RUNS = 8

private fun ProjectedRun.cardTitle(): String =
    firstStepLabel ?: when (kind) {
        RunKind.MANAGER -> tr("Manager work", "ম্যানেজারের কাজ")
        RunKind.VOICE -> tr("Voice work", "ভয়েসের কাজ")
        RunKind.WORKER -> tr("Worker task", "ওয়ার্কারের কাজ")
        RunKind.CRON -> tr("Scheduled task", "নির্ধারিত কাজ")
    }

@Composable
private fun RunActivityCard(run: ProjectedRun) {
    val palette = LocalPalette.current
    var expanded by remember(run.id) { mutableStateOf(run.state == RunState.RUNNING) }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 2.dp)
            .glass(accent = if (run.failed > 0 || run.state == RunState.FAILED) palette.danger else palette.muted, strength = 0.6f)
            .clickable { expanded = !expanded }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        val led = when {
            run.failed > 0 || run.state == RunState.FAILED -> palette.danger
            run.state == RunState.COMPLETED -> palette.secondary
            else -> palette.primary
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(led))
            Text(
                run.cardTitle(),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = palette.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                tr("${run.steps.size} steps", "${run.steps.size} ধাপ"),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
            Text(if (expanded) "⌄" else "›", style = MaterialTheme.typography.titleMedium, color = palette.muted)
        }
        val latest = run.latestStep
        Text(
            latest?.let { tr("Latest: ${it.label} · ${it.state.label}", "সর্বশেষ: ${it.label} · ${stepStateBn(it.state)}") }
                ?: run.detail
                ?: when (run.state) {
                    RunState.RUNNING -> tr("Work in progress", "কাজ চলছে")
                    RunState.WAITING -> tr("Waiting for input", "ইনপুটের অপেক্ষায়")
                    RunState.COMPLETED -> tr("Work completed", "কাজ শেষ")
                    RunState.FAILED -> tr("Stopped with a problem", "সমস্যায় থেমেছে")
                    RunState.CANCELLED -> tr("Work stopped", "কাজ থেমেছে")
                },
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (expanded) {
            run.steps.forEach { step ->
                var showOutput by remember(run.id, step.id) { mutableStateOf(false) }
                val tint = when (step.state) {
                    StepState.RUNNING -> palette.primary
                    StepState.SUCCEEDED -> palette.secondary
                    StepState.FAILED -> palette.danger
                    StepState.UNVERIFIED -> palette.muted
                }
                Column(Modifier.fillMaxWidth().clickable { showOutput = !showOutput }.padding(vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(tint))
                        Text(
                            step.label,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(stepStateBn(step.state), style = MaterialTheme.typography.labelSmall, color = tint)
                    }
                    step.detail?.takeIf { it.isNotBlank() }?.let {
                        Text(it, modifier = Modifier.padding(start = 15.dp), style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    }
                    if (showOutput && !step.output.isNullOrBlank()) {
                        Text(
                            step.output,
                            modifier = Modifier.fillMaxWidth().padding(start = 15.dp, top = 5.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onSurface,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        )
                        HudCopyButton(
                            label = tr("Copy output", "আউটপুট কপি"),
                            value = step.output,
                            tint = palette.muted,
                            modifier = Modifier.padding(start = 11.dp),
                        )
                    }
                }
            }
            run.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = palette.muted) }
        }
    }
}

private fun stepStateBn(state: StepState): String = when (state) {
    StepState.RUNNING -> tr("running", "চলছে")
    StepState.SUCCEEDED -> tr("done", "সম্পন্ন")
    StepState.FAILED -> tr("failed", "ব্যর্থ")
    StepState.UNVERIFIED -> tr("unchecked", "যাচাই হয়নি")
}

@Composable
private fun DiffCard(diff: ProjectedDiff) {
    val palette = LocalPalette.current
    var open by remember(diff.path, diff.text) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp)
            .glass(accent = palette.muted, strength = 0.5f)
            .clickable { open = !open }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (diff.added + diff.removed > 0) palette.secondary else palette.muted))
            Text(
                tr("What changed · ${diff.path}", "কী বদলাল · ${diff.path}"),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = palette.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("+${diff.added} −${diff.removed}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            Text(if (open) "⌄" else "›", style = MaterialTheme.typography.titleMedium, color = palette.muted)
        }
        if (diff.truncated) {
            Text(tr("cut short", "সংক্ষিপ্ত"), style = MaterialTheme.typography.labelSmall, color = palette.muted)
        }
        if (open) {
            diff.text.lines().forEach { line ->
                val color = when {
                    line.startsWith("+++") || line.startsWith("---") -> palette.muted
                    line.startsWith("+") -> palette.secondary
                    line.startsWith("-") -> palette.danger
                    else -> palette.onSurface
                }
                Text(
                    line.ifEmpty { " " },
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                )
            }
            HudCopyButton(
                label = tr("Copy diff", "ডিফ কপি"),
                value = diff.text,
                tint = palette.muted,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun InputBar(
    micOn: Boolean,
    running: Boolean,
    showMic: Boolean,
    seedText: String,
    seedId: Long,
    notice: String?,
    onSend: (String) -> Unit,
    onMic: () -> Unit,
    onStop: () -> Unit,
) {
    val palette = LocalPalette.current
    var draft by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(seedId) {
        if (seedId != 0L) draft = seedText
    }
    val send = {
        val text = draft.trim()
        if (text.isNotEmpty()) {
            onSend(text)
            draft = ""
        }
    }
    Column(Modifier.fillMaxWidth()) {
        notice?.let {
            Text(
                it,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (running) {
                HudIconButton(Icons.Rounded.PowerSettingsNew, tr("Stop agent", "এজেন্ট বন্ধ করুন"), onStop, size = 48.dp, tint = palette.danger)
            }
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp, max = 140.dp).glass(strength = 0.8f)
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.isEmpty()) {
                    Text(tr("Message Arohi…", "আরোহীকে লিখুন…"), style = MaterialTheme.typography.bodyLarge, color = palette.muted)
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.onSurface),
                    cursorBrush = SolidColor(palette.primary),
                )
            }
            if (draft.isBlank() && showMic) {
                HudIconButton(
                    if (micOn) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                    tr("Microphone", "মাইক্রোফোন"),
                    onMic,
                    size = 48.dp,
                    tint = if (micOn) palette.primary else palette.muted,
                    filled = micOn,
                )
            } else {
                HudIconButton(Icons.AutoMirrored.Rounded.Send, tr("Send", "পাঠান"), send, size = 48.dp, filled = true)
            }
        }
    }
}
