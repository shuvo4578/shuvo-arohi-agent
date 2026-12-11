package dev.arohi.agent.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.execWithRiskApproval
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.math.sqrt

private data class TerminalEntry(
    val command: String,
    val output: String,
    val exitCode: Int,
    val durationMs: Long,
)

private class TerminalSessionState(
    val id: Int,
    val title: String,
) {
    val entries = mutableStateListOf<TerminalEntry>()
    val commandHistory = mutableStateListOf<String>()
    var historyIndex by mutableIntStateOf(-1)
    var input by mutableStateOf("")
    var isRunning by mutableStateOf(false)
    var runningJob: Job? = null
}

// Shortcut chips & suggestions are managed via TerminalShortcutManager
// so that both Arohi agent and the Terminal UI share the same data.

@Composable
fun TerminalScreen(app: ArohiApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()

    // Multiple Sessions state
    var nextSessionId by remember { mutableIntStateOf(2) }
    val sessions = remember {
        mutableStateListOf(TerminalSessionState(1, "Session 1"))
    }
    var activeSessionIndex by remember { mutableIntStateOf(0) }
    val currentSession = sessions.getOrNull(activeSessionIndex) ?: sessions.first()

    // Shortcut chips & suggestions from shared TerminalShortcutManager
    val customChips by app.terminalShortcuts.shortcuts.collectAsState()
    var chipToDelete by remember { mutableStateOf<String?>(null) }
    var showAddChipDialog by remember { mutableStateOf(false) }
    var newChipText by remember { mutableStateOf("") }

    var isCtrlActive by remember { mutableStateOf(false) }
    var isAltActive by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }

    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()

    // Helper to scroll instantly to bottom on any new event
    fun scrollToBottom(smooth: Boolean = false) {
        scope.launch {
            val targetIndex = currentSession.entries.size + 5
            if (smooth) {
                listState.animateScrollToItem(targetIndex)
            } else {
                listState.scrollToItem(targetIndex)
            }
        }
    }

    // Auto-scroll when user starts typing something new
    LaunchedEffect(currentSession.input) {
        if (currentSession.input.isNotEmpty()) {
            scrollToBottom(smooth = false)
        }
    }

    fun runSessionCommand(cmdText: String) {
        val trimmed = cmdText.trim()
        if (trimmed.isEmpty() || currentSession.isRunning) return

        if (trimmed == "clear" || trimmed == "cls") {
            currentSession.entries.clear()
            currentSession.input = ""
            return
        }

        currentSession.commandHistory.add(trimmed)
        currentSession.historyIndex = -1
        currentSession.input = ""
        currentSession.isRunning = true

        val currentEntryIndex = currentSession.entries.size
        currentSession.entries.add(TerminalEntry(trimmed, "", 0, 0L))
        scrollToBottom(smooth = false)

        currentSession.runningJob = scope.launch {
            try {
                val res = app.sandbox.execWithRiskApproval(
                    trimmed,
                    app.permissions,
                    timeoutSeconds = 180,
                    onOutputChunk = { chunk ->
                        if (currentEntryIndex < currentSession.entries.size) {
                            val prev = currentSession.entries[currentEntryIndex]
                            currentSession.entries[currentEntryIndex] = prev.copy(output = prev.output + chunk)
                            scrollToBottom(smooth = false)
                        }
                    },
                )
                if (currentEntryIndex < currentSession.entries.size) {
                    currentSession.entries[currentEntryIndex] = TerminalEntry(trimmed, res.output, res.exitCode, res.durationMs)
                }
            } catch (e: Exception) {
                if (currentEntryIndex < currentSession.entries.size) {
                    currentSession.entries[currentEntryIndex] = TerminalEntry(trimmed, "Error: ${e.message}", -1, 0L)
                }
            } finally {
                currentSession.isRunning = false
                currentSession.runningJob = null
                scrollToBottom(smooth = false)
            }
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    HudScreen(
        title = tr("Terminal", "টার্মিনাল"),
        onBack = onBack,
        actions = {
            HudIconButton(
                icon = Icons.Rounded.DeleteOutline,
                description = tr("Clear screen", "স্ক্রিন মুছুন"),
                onClick = { currentSession.entries.clear() },
            )
            HudIconButton(
                icon = Icons.Rounded.Refresh,
                description = tr("Reset sandbox", "রিসেট স্যান্ডবক্স"),
                onClick = { showResetDialog = true },
            )
        },
    ) {
        Column(
            Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Sessions Tab Bar (Termux multi-session style)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                sessions.forEachIndexed { index, session ->
                    val isActive = index == activeSessionIndex
                    val tabBg = if (isActive) palette.primary.copy(alpha = 0.25f) else palette.surface.copy(alpha = 0.4f)
                    val borderColor = if (isActive) palette.primary else palette.surface.copy(alpha = 0.5f)

                    Row(
                        modifier = Modifier
                            .background(tabBg, RoundedCornerShape(6.dp))
                            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
                            .clickable {
                                activeSessionIndex = index
                                focusRequester.requestFocus()
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = session.title,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                            color = if (isActive) palette.primary else palette.onSurface.copy(alpha = 0.7f),
                        )
                        if (sessions.size > 1) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Close session",
                                tint = palette.muted,
                                modifier = Modifier
                                    .size(14.dp)
                                    .clickable {
                                        session.runningJob?.cancel()
                                        sessions.removeAt(index)
                                        if (activeSessionIndex >= sessions.size) {
                                            activeSessionIndex = sessions.size - 1
                                        }
                                    },
                            )
                        }
                    }
                }

                // Add New Session Button
                Box(
                    modifier = Modifier
                        .background(palette.surface.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                        .border(1.dp, palette.primary.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                        .clickable {
                            val newSession = TerminalSessionState(nextSessionId, "Session $nextSessionId")
                            nextSessionId++
                            sessions.add(newSession)
                            activeSessionIndex = sessions.size - 1
                            focusRequester.requestFocus()
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "New Session", tint = palette.primary, modifier = Modifier.size(14.dp))
                        Text(tr("New", "নতুন"), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = palette.primary)
                    }
                }
            }

            // Main Terminal Window (Click anywhere to focus keyboard like Termux)
            val selectionState = rememberSelectionState()
            var showTerminalMenu by remember { mutableStateOf(false) }
            val hasSelection = selectionState.selectedTexts.isNotEmpty()
            val isMenuVisible = showTerminalMenu || hasSelection

            val noOpToolbarProvider = remember {
                object : TextContextMenuProvider {
                    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
                        awaitCancellation()
                    }
                }
            }
            val noOpTextToolbar = remember {
                object : TextToolbar {
                    override val status: TextToolbarStatus get() = TextToolbarStatus.Hidden
                    override fun hide() {}
                    override fun showMenu(
                        rect: Rect,
                        onCopyRequested: (() -> Unit)?,
                        onPasteRequested: (() -> Unit)?,
                        onCutRequested: (() -> Unit)?,
                        onSelectAllRequested: (() -> Unit)?,
                    ) {}
                }
            }

            CompositionLocalProvider(
                LocalTextContextMenuToolbarProvider provides noOpToolbarProvider,
                LocalTextToolbar provides noOpTextToolbar,
            ) {
                val trimmedInput = currentSession.input.trim()
                val suggestions = remember(trimmedInput, customChips, currentSession.commandHistory.toList()) {
                    if (trimmedInput.isEmpty()) {
                        emptyList()
                    } else {
                        val pool = (customChips + currentSession.commandHistory).distinct()
                        pool.filter { it.startsWith(trimmedInput, ignoreCase = true) && it != trimmedInput }
                    }
                }

                Box(
                    Modifier.weight(1f).fillMaxWidth()
                        .background(Color(0xFF0C1017), RoundedCornerShape(8.dp))
                        .border(1.dp, palette.primary.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                                val downTime = System.currentTimeMillis()
                                var moved = false
                                var upChange: PointerInputChange? = null

                                while (true) {
                                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null) break
                                    val dist = change.position - down.position
                                    if (sqrt(dist.x * dist.x + dist.y * dist.y) > viewConfiguration.touchSlop) {
                                        moved = true
                                    }
                                    if (!change.pressed) {
                                        upChange = change
                                        break
                                    }
                                }

                                val elapsed = System.currentTimeMillis() - downTime
                                if (!moved && upChange != null) {
                                    if (elapsed < viewConfiguration.longPressTimeoutMillis) {
                                        // Tap anywhere on the terminal opens keyboard and focuses input
                                        focusRequester.requestFocus()
                                        keyboardController?.show()
                                        if (!hasSelection) {
                                            showTerminalMenu = false
                                        }
                                    } else {
                                        // Long-press anywhere opens the terminal action menu
                                        showTerminalMenu = true
                                    }
                                }
                            }
                        }
                        .padding(10.dp),
                ) {
                    SelectionContainer(state = selectionState) {
                        LazyColumn(
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                        item {
                            Column {
                                Text(
                                    "Arohi Linux Sandbox (Alpine v3.24.4, aarch64, PRoot) · ${currentSession.title}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = palette.primary,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    "Tap screen to type. Manage sessions & shortcuts below.",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = palette.muted,
                                )
                                Spacer(Modifier.height(4.dp))
                                Box(Modifier.fillMaxWidth().height(1.dp).background(palette.primary.copy(alpha = 0.2f)))
                            }
                        }

                        itemsIndexed(currentSession.entries) { _, entry ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "arohi:~$ ",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.secondary,
                                    )
                                    Text(
                                        entry.command,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp,
                                        color = palette.onSurface,
                                    )
                                }
                                if (entry.output.isNotEmpty()) {
                                    Text(
                                        entry.output,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = if (entry.exitCode == 0) palette.onSurface.copy(alpha = 0.9f) else palette.danger,
                                    )
                                }
                                if (entry.durationMs > 0L) {
                                    Text(
                                        "[exit: ${entry.exitCode} · ${entry.durationMs}ms]",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = palette.muted.copy(alpha = 0.7f),
                                    )
                                }
                            }
                        }

                        // Autocomplete Suggestions Inline (Rendered right ABOVE active prompt so typed text is never covered)
                        if (suggestions.isNotEmpty() && !currentSession.isRunning) {
                            item {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(palette.surface.copy(alpha = 0.95f), RoundedCornerShape(6.dp))
                                        .border(1.dp, palette.primary.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        tr("Suggestions (Tap to fill):", "পরামর্শ (ট্যাপ করে লিখুন):"),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = palette.muted,
                                    )
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        suggestions.take(8).forEach { suggestion ->
                                            Box(
                                                modifier = Modifier
                                                    .background(palette.primary.copy(alpha = 0.15f), RoundedCornerShape(4.dp))
                                                    .border(1.dp, palette.primary.copy(alpha = 0.4f), RoundedCornerShape(4.dp))
                                                    .clickable {
                                                        currentSession.input = suggestion
                                                        focusRequester.requestFocus()
                                                        keyboardController?.show()
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                            ) {
                                                Text(
                                                    suggestion,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    color = palette.primary,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Active live typing prompt line right inside the terminal screen
                        item {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    focusRequester.requestFocus()
                                    keyboardController?.show()
                                },
                            ) {
                                Text(
                                    "arohi:~$ ",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.secondary,
                                )

                                if (currentSession.isRunning) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 2.dp,
                                            color = palette.primary,
                                        )
                                        Text(
                                            "Executing...",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            color = palette.muted,
                                        )
                                    }
                                } else {
                                    BasicTextField(
                                        value = currentSession.input,
                                        onValueChange = { newValue ->
                                            if (isCtrlActive) {
                                                if (newValue.endsWith("c") || newValue.endsWith("C")) {
                                                    currentSession.runningJob?.cancel()
                                                    currentSession.input = ""
                                                    isCtrlActive = false
                                                    return@BasicTextField
                                                } else if (newValue.endsWith("l") || newValue.endsWith("L")) {
                                                    currentSession.entries.clear()
                                                    currentSession.input = ""
                                                    isCtrlActive = false
                                                    return@BasicTextField
                                                }
                                            }
                                            currentSession.input = newValue
                                        },
                                        modifier = Modifier.weight(1f).focusRequester(focusRequester),
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                            color = palette.onSurface,
                                            fontSize = 13.sp,
                                        ),
                                        cursorBrush = SolidColor(palette.primary),
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                        keyboardActions = KeyboardActions(onGo = {
                                            runSessionCommand(currentSession.input)
                                        }),
                                    )
                                }
                            }
                        }
                    }
                }

                // Floating Action Toolbar (Non-blocking, Copy/Paste/Select All everywhere)
                if (isMenuVisible) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = palette.surface,
                        border = BorderStroke(1.dp, palette.primary.copy(alpha = 0.8f)),
                        shadowElevation = 8.dp,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 4.dp)
                            .zIndex(10f),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            // Copy
                            TextButton(
                                onClick = {
                                    val textToCopy = if (hasSelection) {
                                        selectionState.selectedTexts.joinToString("\n") { it.text }
                                    } else {
                                        buildString {
                                            currentSession.entries.forEach { e ->
                                                append("arohi:~$ ").append(e.command).append("\n")
                                                if (e.output.isNotEmpty()) append(e.output).append("\n")
                                            }
                                        }
                                    }
                                    if (textToCopy.isNotEmpty()) {
                                        val clipManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipManager?.setPrimaryClip(ClipData.newPlainText("Terminal", textToCopy))
                                        Toast.makeText(context, tr("Copied", "কপি হয়েছে"), Toast.LENGTH_SHORT).show()
                                    }
                                    selectionState.clear()
                                    showTerminalMenu = false
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy",
                                    tint = palette.primary,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (hasSelection) tr("Copy", "কপি") else tr("Copy Screen", "সব কপি"),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = palette.onSurface,
                                )
                            }

                            Box(Modifier.height(16.dp).width(1.dp).background(palette.primary.copy(alpha = 0.3f)))

                            // Paste
                            TextButton(
                                onClick = {
                                    val clipManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clipText = clipManager?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                    if (clipText.isNotEmpty()) {
                                        currentSession.input += clipText
                                        focusRequester.requestFocus()
                                        scrollToBottom(smooth = false)
                                    }
                                    selectionState.clear()
                                    showTerminalMenu = false
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.ContentPaste,
                                    contentDescription = "Paste",
                                    tint = palette.primary,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = tr("Paste", "পেস্ট"),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = palette.onSurface,
                                )
                            }

                            Box(Modifier.height(16.dp).width(1.dp).background(palette.primary.copy(alpha = 0.3f)))

                            // Select all
                            TextButton(
                                onClick = {
                                    selectionState.selectAll()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = tr("Select all", "সব সিলেক্ট"),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = palette.onSurface,
                                )
                            }

                            // Close button
                            IconButton(
                                onClick = {
                                    selectionState.clear()
                                    showTerminalMenu = false
                                },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "Close",
                                    tint = palette.muted,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

            // Customizable Quick Command Chips (Swipeable horizontally, Long press to delete)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Add Shortcut Button (+)
                Box(
                    Modifier
                        .background(palette.primary.copy(alpha = 0.2f), RoundedCornerShape(4.dp))
                        .border(1.dp, palette.primary, RoundedCornerShape(4.dp))
                        .clickable { showAddChipDialog = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Add shortcut", tint = palette.primary, modifier = Modifier.size(13.dp))
                        Text("Add", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = palette.primary)
                    }
                }

                customChips.forEach { chip ->
                    Box(
                        Modifier
                            .background(palette.surface.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                            .border(1.dp, palette.primary.copy(alpha = 0.25f), RoundedCornerShape(4.dp))
                            .combinedClickable(
                                onClick = { runSessionCommand(chip) },
                                onLongClick = { chipToDelete = chip },
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(chip, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = palette.primary)
                    }
                }
            }

            // Termux-style Extra Keys Row
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // ESC
                ExtraKeyButton("ESC", onClick = {
                    currentSession.input = ""
                    focusRequester.requestFocus()
                })

                // TAB
                ExtraKeyButton("TAB", onClick = {
                    currentSession.input += "  "
                    focusRequester.requestFocus()
                })

                // CTRL toggle
                ExtraKeyButton("CTRL", active = isCtrlActive, onClick = {
                    isCtrlActive = !isCtrlActive
                    focusRequester.requestFocus()
                })

                // ALT toggle
                ExtraKeyButton("ALT", active = isAltActive, onClick = {
                    isAltActive = !isAltActive
                    focusRequester.requestFocus()
                })

                // UP arrow (History back)
                ExtraKeyButton("↑", onClick = {
                    if (currentSession.commandHistory.isNotEmpty()) {
                        if (currentSession.historyIndex < currentSession.commandHistory.size - 1) {
                            currentSession.historyIndex++
                            currentSession.input = currentSession.commandHistory[currentSession.commandHistory.size - 1 - currentSession.historyIndex]
                        }
                    }
                    focusRequester.requestFocus()
                })

                // DOWN arrow (History forward)
                ExtraKeyButton("↓", onClick = {
                    if (currentSession.historyIndex > 0) {
                        currentSession.historyIndex--
                        currentSession.input = currentSession.commandHistory[currentSession.commandHistory.size - 1 - currentSession.historyIndex]
                    } else if (currentSession.historyIndex == 0) {
                        currentSession.historyIndex = -1
                        currentSession.input = ""
                    }
                    focusRequester.requestFocus()
                })

                // Special characters
                ExtraKeyButton("|", onClick = { currentSession.input += "|"; focusRequester.requestFocus() })
                ExtraKeyButton("/", onClick = { currentSession.input += "/"; focusRequester.requestFocus() })
                ExtraKeyButton("-", onClick = { currentSession.input += "-"; focusRequester.requestFocus() })
                ExtraKeyButton("~", onClick = { currentSession.input += "~"; focusRequester.requestFocus() })
                ExtraKeyButton("$", onClick = { currentSession.input += "$"; focusRequester.requestFocus() })
                ExtraKeyButton("&", onClick = { currentSession.input += "&"; focusRequester.requestFocus() })

                // CTRL+C cancel
                ExtraKeyButton("CTRL+C", onClick = {
                    if (currentSession.isRunning) {
                        currentSession.runningJob?.cancel()
                        currentSession.isRunning = false
                        currentSession.entries.add(TerminalEntry(currentSession.input, "^C (cancelled)", -1, 0L))
                    } else {
                        currentSession.input = ""
                    }
                    isCtrlActive = false
                    focusRequester.requestFocus()
                })
            }
        }
    }

    // Add Shortcut Command Dialog
    if (showAddChipDialog) {
        Dialog(onDismissRequest = { showAddChipDialog = false }) {
            Box(
                Modifier
                    .background(palette.surface, RoundedCornerShape(12.dp))
                    .border(1.dp, palette.primary.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .padding(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        tr("Add Shortcut Command", "নতুন শর্টকাট কমান্ড যোগ করুন"),
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onSurface,
                        fontWeight = FontWeight.Bold,
                    )
                    OutlinedTextField(
                        value = newChipText,
                        onValueChange = { newChipText = it },
                        label = { Text("Command (e.g. node -v)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = {
                            showAddChipDialog = false
                            newChipText = ""
                        }) {
                            Text(tr("Cancel", "বাতিল"), color = palette.muted)
                        }
                        Spacer(Modifier.width(8.dp))
                        TextButton(
                            onClick = {
                                val trimmed = newChipText.trim()
                                if (trimmed.isNotEmpty()) {
                                    app.terminalShortcuts.add(trimmed)
                                }
                                newChipText = ""
                                showAddChipDialog = false
                            },
                        ) {
                            Text(tr("Save", "সেভ করুন"), color = palette.primary)
                        }
                    }
                }
            }
        }
    }

    // Delete Shortcut Command Dialog (Triggered on Long Press)
    chipToDelete?.let { chip ->
        ConfirmDialog(
            title = tr("Delete Shortcut?", "শর্টকাট মুছে ফেলবেন?"),
            message = tr("Remove '$chip' from shortcut chips?", "আপনি কি '$chip' শর্টকাটটি মুছে ফেলতে চান?"),
            confirmText = tr("Delete", "মুছুন"),
            onConfirm = {
                app.terminalShortcuts.remove(chip)
                chipToDelete = null
            },
            onDismiss = { chipToDelete = null },
        )
    }

    if (showResetDialog) {
        ConfirmDialog(
            title = tr("Reset Linux Sandbox?", "লিনাক্স স্যান্ডবক্স রিসেট করবেন?"),
            message = tr(
                "This will wipe all installed packages and files inside Alpine Linux and restore fresh defaults.",
                "এটি আলপাইন লিনাক্সের ভেতরের সমস্ত ইনস্টল করা প্যাকেজ ও ফাইল মুছে সম্পূর্ণ নতুন অবস্থায় ফিরিয়ে দেবে।",
            ),
            confirmText = tr("Reset", "রিসেট"),
            onConfirm = {
                showResetDialog = false
                scope.launch {
                    currentSession.isRunning = true
                    try {
                        val ok = app.sandbox.reset()
                        currentSession.entries.clear()
                        currentSession.entries.add(
                            TerminalEntry(
                                "reset",
                                if (ok) "Sandbox reset complete. Clean Alpine Linux environment restored." else "Reset failed.",
                                if (ok) 0 else -1,
                                0L,
                            ),
                        )
                    } finally {
                        currentSession.isRunning = false
                    }
                }
            },
            onDismiss = { showResetDialog = false },
        )
    }
}

@Composable
private fun ExtraKeyButton(
    text: String,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val bg = if (active) palette.primary else palette.surface.copy(alpha = 0.6f)
    val textColor = if (active) palette.surface else palette.onSurface
    val borderColor = if (active) palette.primary else palette.primary.copy(alpha = 0.35f)

    Box(
        Modifier
            .background(bg, RoundedCornerShape(4.dp))
            .border(1.dp, borderColor, RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = textColor,
        )
    }
}
