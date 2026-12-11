package dev.arohi.agent.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.ExtractionRunState
import dev.arohi.agent.agent.ExtractionStatus
import dev.arohi.agent.agent.InstructionFile
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.Memory
import dev.arohi.agent.net.ApiException
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.io.IOException

private const val SEARCH_RESULTS = 50
private val MEMORY_KINDS = listOf("", "fact", "preference", "episode")

/** Long-term memory, lessons, and instruction-file editors. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemoryScreen(app: ArohiApp, settings: AppSettings, onBack: () -> Unit) {
    // Null is the memory tab; otherwise the instruction file being edited.
    var file by rememberSaveable { mutableStateOf<InstructionFile?>(null) }
    var lessonsTab by rememberSaveable { mutableStateOf(false) }

    HudScreen(tr("Memory & Instructions", "মেমোরি ও নির্দেশনা"), onBack) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HudChip(tr("Memory", "মেমোরি"), selected = file == null && !lessonsTab, onClick = { lessonsTab = false; file = null })
            HudChip(tr("Lessons", "শিক্ষা"), selected = file == null && lessonsTab, onClick = { lessonsTab = true; file = null })
            InstructionFile.entries.forEach { entry ->
                val label = when (entry) {
                    InstructionFile.MEMORY_PROMPT -> tr("Memory Prompt", "মেমোরি প্রম্পট")
                    InstructionFile.CODING_WORKER -> tr("Coding Worker", "কোডিং ওয়ার্কার")
                    InstructionFile.RESEARCH_WORKER -> tr("Research Worker", "রিসার্চ ওয়ার্কার")
                    InstructionFile.MANAGER_PROMPT -> tr("Manager", "ম্যানেজার")
                    else -> entry.fileName
                }
                HudChip(label, selected = file == entry, onClick = { lessonsTab = false; file = entry })
            }
        }
        Spacer(Modifier.height(14.dp))
        val current = file
        if (current == null && lessonsTab) {
            LessonsList(app, Modifier.weight(1f))
        } else if (current == null) {
            MemoryList(app, Modifier.weight(1f))
        } else {
            InstructionEditor(app, current, settings.fileLimits, Modifier.weight(1f))
        }
    }
}

/** Shows the extraction job state with approximate operation counts and a manual run button. */
@Composable
private fun ExtractionStatusPanel(app: ArohiApp) {
    val palette = LocalPalette.current
    val sessionId by app.chat.sessionId.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Bumped after a manual run so the panel re-reads the job table.
    var refresh by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<ExtractionStatus?>(null) }
    var message by remember { mutableStateOf("") }
    var failedRun by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        status = app.memoryPipeline.status()
    }

    HudPanel(tr("Status", "স্ট্যাটাস"), padding = 14.dp) {
        val shown = status
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                tr("Last extraction: ", "শেষ এক্সট্রাকশন: ") + (shown?.lastExtractionAt?.let {
                    DateUtils.getRelativeTimeSpanString(it).toString()
                } ?: tr("never", "কখনও নয়")),
                style = MaterialTheme.typography.bodySmall,
                color = palette.onSurface,
            )
            Text(
                tr(
                    "Add/update operations (approx., completed jobs): ",
                    "অ্যাড/আপডেট অপারেশন (আনুমানিক, সম্পন্ন জব): ",
                ) + (shown?.completedJobCount ?: 0),
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
            Text(
                tr("Failed extractions: ", "ব্যর্থ এক্সট্রাকশন: ") + (shown?.failedJobCount ?: 0),
                style = MaterialTheme.typography.bodySmall,
                color = if ((shown?.failedJobCount ?: 0) > 0) palette.danger else palette.muted,
            )
            if (shown?.configured == false) {
                Text(
                    tr("Memory model URL or model is not configured.", "মেমোরি মডেলের URL বা model সেট করা নেই।"),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.danger,
                )
            }
            shown?.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                Text(
                    tr("Last error: ", "শেষ ত্রুটি: ") + error,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.danger,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudButton(
                    tr("Run now", "এখনই চালান"),
                    onClick = {
                        if (sessionId.isBlank()) return@HudButton
                        busy = true
                        message = ""
                        scope.launch {
                            try {
                                val result = app.memoryPipeline.extractWithResult(sessionId)
                                failedRun = result.state == ExtractionRunState.FAILED
                                message = when {
                                    result.state == ExtractionRunState.NO_NEW_INPUT ->
                                        tr("No new messages to process", "প্রক্রিয়া করার নতুন বার্তা নেই")
                                    result.state == ExtractionRunState.FAILED ->
                                        tr("Extraction failed: ${result.error ?: "unknown error"}", "এক্সট্রাকশন ব্যর্থ: ${result.error ?: "অজানা ত্রুটি"}")
                                    result.memoryChanges == 0 ->
                                        tr("Extraction finished; no new memories were added", "এক্সট্রাকশন শেষ; নতুন মেমোরি যোগ হয়নি")
                                    else ->
                                        tr("Extraction finished; ${result.memoryChanges} memories added or updated", "এক্সট্রাকশন শেষ; ${result.memoryChanges}টি মেমোরি যোগ বা আপডেট হয়েছে")
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failedRun = true
                                message = e.message ?: e.javaClass.simpleName
                            } finally {
                                busy = false
                                refresh++
                            }
                        }
                    },
                    icon = Icons.Rounded.Sync,
                    enabled = !busy && sessionId.isNotBlank(),
                )
                if (busy) {
                    Text(tr("Running", "চলছে"), style = MaterialTheme.typography.labelSmall, color = palette.secondary)
                }
            }
            if (message.isNotEmpty()) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failedRun) palette.danger else palette.muted,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryList(app: ArohiApp, modifier: Modifier) {
    val version by app.memory.changes.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var memories by remember { mutableStateOf<List<Memory>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Memory?>(null) }
    var deleting by remember { mutableStateOf<Memory?>(null) }
    var selectedKind by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(version, query) {
        memories = if (query.isBlank()) {
            app.memory.list()
        } else {
            app.memory.search(query.trim(), SEARCH_RESULTS, semantic = false)
        }
    }

    Column(modifier.fillMaxWidth().navigationBarsPadding().imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HudTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                placeholder = tr("Search memories", "মেমোরি খুঁজুন"),
            )
            HudIconButton(Icons.Rounded.Add, tr("Add memory", "মেমোরি যোগ করুন"), { adding = true }, filled = true)
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MEMORY_KINDS.forEach { kind ->
                val label = when (kind) {
                    "" -> tr("All", "সব")
                    "fact" -> tr("Fact", "তথ্য")
                    "preference" -> tr("Preference", "পছন্দ")
                    else -> tr("Episode", "প্রসঙ্গ")
                }
                HudChip(label, selected = selectedKind == kind, onClick = { selectedKind = kind })
            }
        }
        val shown = memories?.filter { selectedKind.isBlank() || it.kind == selectedKind }
        when {
            shown == null -> Unit
            shown.isEmpty() && memories.orEmpty().isEmpty() && query.isBlank() -> EmptyHint(
                tr(
                    "No memories yet. Arohi saves lasting facts here as you talk, and you can add your own.",
                    "এখনও কোনো মেমোরি নেই। কথা বলার সময় আরোহী স্থায়ী তথ্য এখানে রাখে, আপনিও যোগ করতে পারেন।",
                ),
            )
            shown.isEmpty() -> EmptyHint(tr("Nothing matches", "কিছু মেলেনি"))
            else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(shown, key = { it.id }) { memory ->
                    MemoryCard(memory, onEdit = { editing = memory }, onDelete = { deleting = memory }, onPin = {
                        app.scope.launch { app.memory.setPinned(memory.id, !memory.pinned) }
                    })
                }
                item { ReindexRow(app) }
            }
        }
        ExtractionStatusPanel(app)
    }

    if (adding) {
        MemoryDialog(
            initial = null,
            onSave = { text, tags -> app.scope.launch { app.memory.add(text, tags) } },
            onDismiss = { adding = false },
        )
    }
    editing?.let { memory ->
        MemoryDialog(
            initial = memory,
            onSave = { text, tags -> app.scope.launch { app.memory.update(memory.id, text, tags) } },
            onDismiss = { editing = null },
        )
    }
    deleting?.let { memory ->
        ConfirmDialog(
            title = tr("Delete this memory?", "এই মেমোরি মুছবেন?"),
            message = memory.text,
            confirmText = tr("Delete", "মুছুন"),
            onConfirm = { app.scope.launch { app.memory.delete(memory.id) } },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun MemoryCard(memory: Memory, onEdit: () -> Unit, onDelete: () -> Unit, onPin: () -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().glass(ChipShape, strength = 0.7f).padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(memory.text, style = MaterialTheme.typography.bodyMedium, color = palette.onSurface)
            if (memory.tags.isNotEmpty()) {
                Text(
                    memory.tags.joinToString("  ") { "#$it" },
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.secondary,
                )
            }
            Text(
                DateUtils.getRelativeTimeSpanString(memory.updated).toString(),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
        }
        HudIconButton(Icons.Rounded.PushPin, tr(if (memory.pinned) "Unpin" else "Pin", if (memory.pinned) "আনপিন" else "পিন"), onPin, size = 36.dp, tint = if (memory.pinned) palette.primary else palette.muted)
        HudIconButton(Icons.Rounded.Edit, tr("Edit", "সম্পাদনা"), onEdit, size = 36.dp)
        HudIconButton(Icons.Rounded.Delete, tr("Delete", "মুছুন"), onDelete, size = 36.dp, tint = palette.danger)
    }
}

/** Builds search vectors for memories saved while the embedding model was unreachable or different. */
@Composable
private fun ReindexRow(app: ArohiApp) {
    val scope = rememberCoroutineScope()
    val palette = LocalPalette.current
    var status by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HudButton(
            tr("Rebuild search index", "সার্চ ইনডেক্স আবার তৈরি করুন"),
            onClick = {
                busy = true
                scope.launch {
                    try {
                        val count = app.memory.reindex()
                        failed = false
                        status = tr("Indexed: ", "ইনডেক্স হয়েছে: ") + count
                    } catch (e: ApiException) {
                        failed = true
                        status = e.message.orEmpty()
                    } catch (e: IOException) {
                        failed = true
                        status = tr("Network problem: ", "নেটওয়ার্ক সমস্যা: ") + e.message
                    }
                    busy = false
                }
            },
            icon = Icons.Rounded.Sync,
            enabled = !busy,
        )
        Text(
            status.ifEmpty {
                tr(
                    "Lets Arohi find memories by meaning, using the embedding model from AI Models.",
                    "এআই মডেলের এমবেডিং মডেল দিয়ে আরোহী অর্থ ধরে মেমোরি খুঁজতে পারে।",
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (failed) palette.danger else palette.muted,
        )
    }
}

@Composable
private fun MemoryDialog(initial: Memory?, onSave: (String, List<String>) -> Unit, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    var text by remember { mutableStateOf(initial?.text.orEmpty()) }
    var tags by remember { mutableStateOf(initial?.tags.orEmpty().joinToString(", ")) }

    HudDialog(
        title = if (initial == null) tr("New memory", "নতুন মেমোরি") else tr("Edit memory", "মেমোরি সম্পাদনা"),
        onDismiss = onDismiss,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            HudButton(
                tr("Save", "সেভ"),
                onClick = {
                    onSave(text, tags.split(','))
                    onDismiss()
                },
                primary = true,
                enabled = text.isNotBlank(),
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            HudTextField(
                value = text,
                onValueChange = { text = it },
                label = tr("Fact", "তথ্য"),
                singleLine = false,
                minHeight = 96,
            )
            HudTextField(
                value = tags,
                onValueChange = { tags = it },
                label = tr("Tags, separated by commas", "ট্যাগ, কমা দিয়ে আলাদা"),
                placeholder = "family, work",
            )
        }
    }
}
