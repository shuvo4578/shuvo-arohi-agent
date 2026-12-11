package dev.arohi.agent.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.Skill
import dev.arohi.agent.agent.SkillException
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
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
import java.io.IOException

private const val TAG = "Skills"

/** Lists the skills: switch them on or off, read them, remove them, install new ones. */
@Composable
fun SkillsScreen(app: ArohiApp, onBack: () -> Unit) {
    val version by app.skills.changes.collectAsStateWithLifecycle()
    var skills by remember { mutableStateOf<List<Skill>?>(null) }
    var viewing by remember { mutableStateOf<Skill?>(null) }
    var removing by remember { mutableStateOf<Skill?>(null) }
    var installing by remember { mutableStateOf(false) }

    LaunchedEffect(version) { skills = app.skills.list() }

    HudScreen(
        title = tr("Skills", "স্কিল"),
        onBack = onBack,
        actions = {
            HudIconButton(
                Icons.Rounded.Restore,
                tr("Restore built-in skills", "বিল্ট-ইন স্কিল ফিরিয়ে আনুন"),
                { app.change { app.skills.seedBuiltIns(restore = true) } },
                size = 40.dp,
            )
            HudIconButton(Icons.Rounded.Download, tr("Install a skill", "স্কিল ইনস্টল করুন"), { installing = true }, size = 40.dp)
        },
    ) {
        val shown = skills
        when {
            shown == null -> Unit
            shown.isEmpty() -> EmptyHint(
                tr(
                    "No skills. Restore the built-in ones from the top, install one, or ask Arohi to learn a routine.",
                    "কোনো স্কিল নেই। উপর থেকে বিল্ট-ইন স্কিল ফিরিয়ে আনুন, ইনস্টল করুন, অথবা আরোহীকে কোনো কাজ শিখে রাখতে বলুন।",
                ),
            )
            else -> LazyColumn(
                Modifier.weight(1f).navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(shown, key = { it.name }) { skill ->
                    SkillCard(
                        skill = skill,
                        onActive = { active -> app.change { app.skills.setActive(skill.name, active) } },
                        onView = { viewing = skill },
                        onRemove = { removing = skill },
                    )
                }
            }
        }
    }

    viewing?.let { skill -> SkillDialog(skill, onDismiss = { viewing = null }) }
    removing?.let { skill ->
        ConfirmDialog(
            title = tr("Remove this skill?", "এই স্কিল মুছবেন?"),
            message = "${skill.name}\n\n${skill.description}",
            confirmText = tr("Remove", "মুছুন"),
            onConfirm = { app.change { app.skills.remove(skill.name) } },
            onDismiss = { removing = null },
        )
    }
    if (installing) InstallDialog(app, onDismiss = { installing = false })
}

/** Runs a change to the skills and logs it when the storage fails. */
private fun ArohiApp.change(block: suspend () -> Unit) {
    scope.launch {
        try {
            block()
        } catch (e: IOException) {
            log.error(TAG, "Could not change a skill", e)
        }
    }
}

@Composable
private fun SkillCard(skill: Skill, onActive: (Boolean) -> Unit, onView: () -> Unit, onRemove: () -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().glass(ChipShape, strength = 0.7f).padding(start = 14.dp, top = 12.dp, bottom = 6.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HudSwitchRow(skill.name, skill.active, onActive, description = skill.description.ifEmpty { null })
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                buildString {
                    append("v").append(skill.version)
                    if (skill.files.isNotEmpty()) append("  ·  ").append(skill.files.size).append(tr(" files", " ফাইল"))
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
            HudIconButton(Icons.Rounded.Visibility, tr("View", "দেখুন"), onView, size = 36.dp)
            HudIconButton(Icons.Rounded.Delete, tr("Remove", "মুছুন"), onRemove, size = 36.dp, tint = palette.danger)
        }
    }
}

@Composable
private fun SkillDialog(skill: Skill, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    HudDialog(
        title = skill.name,
        onDismiss = onDismiss,
        buttons = { HudButton(tr("Close", "বন্ধ"), onDismiss, primary = true) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                skill.text.trim(),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = palette.onSurface,
            )
            if (skill.files.isNotEmpty()) {
                HudLabel(tr("Files", "ফাইল"))
                Text(
                    skill.files.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = palette.secondary,
                )
            }
        }
    }
}

@Composable
private fun InstallDialog(app: ArohiApp, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    HudDialog(
        title = tr("Install a skill", "স্কিল ইনস্টল করুন"),
        onDismiss = onDismiss,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            HudButton(
                text = if (busy) tr("Installing…", "ইনস্টল হচ্ছে…") else tr("Install", "ইনস্টল"),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            app.skillInstaller.store(app.skillInstaller.fetch(source))
                            onDismiss()
                        } catch (e: SkillException) {
                            error = e.message
                        } catch (e: IOException) {
                            error = tr("Network or storage problem: ", "নেটওয়ার্ক বা স্টোরেজ সমস্যা: ") + e.message
                        } finally {
                            busy = false
                        }
                    }
                },
                primary = true,
                enabled = !busy && source.isNotBlank(),
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                tr(
                    "Paste a GitHub link to a skill folder, a link to a SKILL.md file, or a path on this phone. " +
                        "Install only skills you trust: their scripts run inside the app.",
                    "স্কিল ফোল্ডারের GitHub লিংক, SKILL.md ফাইলের লিংক, অথবা ফোনের কোনো পাথ দিন। " +
                        "শুধু বিশ্বস্ত স্কিল ইনস্টল করুন: এদের স্ক্রিপ্ট অ্যাপের ভেতরে চলে।",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
            HudTextField(
                value = source,
                onValueChange = { source = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "https://github.com/…",
                monospace = true,
            )
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = palette.danger) }
        }
    }
}
