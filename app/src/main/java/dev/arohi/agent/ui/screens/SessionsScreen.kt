package dev.arohi.agent.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.Edit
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.MAX_TITLE_CHARS
import dev.arohi.agent.data.SessionInfo
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudCopyButton
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch

private const val SEARCH_RESULTS = 50

/** Every saved chat session: open, rename or delete one, or start a new one. */
@Composable
fun SessionsScreen(app: ArohiApp, onBack: () -> Unit) {
    val version by app.sessions.changes.collectAsStateWithLifecycle()
    val currentId by app.chat.sessionId.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var sessions by remember { mutableStateOf<List<SessionInfo>?>(null) }
    var renaming by remember { mutableStateOf<SessionInfo?>(null) }
    var deleting by remember { mutableStateOf<SessionInfo?>(null) }

    LaunchedEffect(version, query) {
        sessions = if (query.isBlank()) app.sessions.list() else app.sessions.search(query.trim(), SEARCH_RESULTS)
    }

    HudScreen(tr("Sessions", "সেশন"), onBack) {
        Column(
            Modifier.weight(1f).fillMaxWidth().navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.weight(1f),
                    placeholder = tr("Search sessions or paste ID", "সেশন খুঁজুন বা আইডি দিন"),
                )
                HudIconButton(
                    Icons.Rounded.Add,
                    tr("New session", "নতুন সেশন"),
                    {
                        app.scope.launch {
                            app.agent.stop()
                            app.chat.startNew()
                        }
                        onBack()
                    },
                    filled = true,
                )
            }
            val shown = sessions
            when {
                shown == null -> Unit
                shown.isEmpty() && query.isBlank() -> EmptyHint(tr("No sessions yet", "এখনও কোনো সেশন নেই"))
                shown.isEmpty() -> EmptyHint(tr("Nothing matches", "কিছু মেলেনি"))
                else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(shown, key = { it.id }) { session ->
                        SessionCard(
                            session = session,
                            current = session.id == currentId,
                            onOpen = {
                                if (session.id != currentId) {
                                    app.scope.launch {
                                        app.agent.stop()
                                        app.chat.open(session.id)
                                    }
                                }
                                onBack()
                            },
                            onRename = { renaming = session },
                            onDelete = { deleting = session },
                        )
                    }
                }
            }
        }
    }

    renaming?.let { session ->
        RenameDialog(
            initial = session.title,
            onSave = { title -> app.scope.launch { app.sessions.rename(session.id, title) } },
            onDismiss = { renaming = null },
        )
    }
    deleting?.let { session ->
        ConfirmDialog(
            title = tr("Delete this session?", "এই সেশন মুছবেন?"),
            message = session.title.ifEmpty { session.id } + "\n" +
                tr("All its messages go with it.", "এর সব মেসেজও মুছে যাবে।"),
            confirmText = tr("Delete", "মুছুন"),
            onConfirm = {
                app.scope.launch {
                    // The live connection belongs to the session on screen.
                    if (session.id == app.chat.sessionId.value) app.agent.stop()
                    app.chat.delete(session.id)
                }
            },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun SessionCard(session: SessionInfo, current: Boolean, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth()
            .glass(ChipShape, accent = if (current) palette.secondary else palette.primary, strength = if (current) 1f else 0.7f)
            .clip(ChipShape)
            .clickable(onClick = onOpen)
            .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                session.title.ifEmpty { tr("Untitled", "নাম নেই") },
                style = MaterialTheme.typography.bodyMedium,
                color = palette.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOfNotNull(
                    tr("In use", "চলছে").takeIf { current },
                    session.id,
                    "${session.messageCount} " + tr("messages", "মেসেজ"),
                    DateUtils.getRelativeTimeSpanString(session.updated).toString(),
                ).joinToString("  ·  "),
                style = MaterialTheme.typography.labelSmall,
                color = if (current) palette.secondary else palette.muted,
            )
        }
        HudCopyButton(label = tr("Copy ID", "আইডি কপি"), value = session.id)
        HudIconButton(Icons.Rounded.Edit, tr("Rename", "নাম বদলান"), onRename, size = 36.dp)
        HudIconButton(Icons.Rounded.Delete, tr("Delete", "মুছুন"), onDelete, size = 36.dp, tint = palette.danger)
    }
}

@Composable
private fun RenameDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    var title by remember { mutableStateOf(initial) }

    HudDialog(
        title = tr("Rename session", "সেশনের নাম বদলান"),
        onDismiss = onDismiss,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            HudButton(
                tr("Save", "সেভ"),
                onClick = {
                    onSave(title.trim())
                    onDismiss()
                },
                primary = true,
                enabled = title.isNotBlank(),
            )
        },
    ) {
        HudTextField(
            value = title,
            onValueChange = { title = it.take(MAX_TITLE_CHARS) },
            label = tr("Title", "নাম"),
        )
    }
}
