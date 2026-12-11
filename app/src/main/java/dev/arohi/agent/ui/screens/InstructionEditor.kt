package dev.arohi.agent.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.FileTooLargeException
import dev.arohi.agent.agent.InstructionFile
import dev.arohi.agent.data.FileLimits
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudSliderRow
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.roundToInt

private const val LIMIT_STEP = 500

/** Editor for one instruction file, with its size against the limit and the previous version. */
@Composable
internal fun InstructionEditor(app: ArohiApp, file: InstructionFile, limits: FileLimits, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val palette = LocalPalette.current
    val version by app.files.changes.collectAsStateWithLifecycle()
    val limit = file.limit(limits)

    // Null until the file has been read.
    var saved by remember(file) { mutableStateOf<String?>(null) }
    var draft by remember(file) { mutableStateOf("") }
    var backup by remember(file) { mutableStateOf<String?>(null) }
    var error by remember(file) { mutableStateOf("") }
    var limitSlider by remember(file, limit) { mutableFloatStateOf(limit.toFloat()) }

    LaunchedEffect(file, version) {
        try {
            val text = app.files.read(file)
            // Keeps what the user is typing when Arohi rewrites the file in the meantime.
            if (saved == null || draft == saved) draft = text
            saved = text
            backup = app.files.readBackup(file)
        } catch (e: IOException) {
            error = tr("Could not read the file: ", "ফাইল পড়া যায়নি: ") + e.message
        }
    }

    val tooLong = draft.length > limit
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SizeMeter(used = draft.length, limit = limit)
        HudTextField(
            value = draft,
            onValueChange = { draft = it },
            singleLine = false,
            monospace = true,
            minHeight = 260,
        )
        if (error.isNotEmpty()) {
            Text(error, style = MaterialTheme.typography.bodySmall, color = palette.danger)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            val previous = backup
            if (previous != null && previous != draft) {
                HudButton(
                    tr("Previous version", "আগের সংস্করণ"),
                    onClick = { draft = previous },
                    icon = Icons.Rounded.History,
                    color = palette.muted,
                )
            }
            HudButton(
                tr("Save", "সেভ"),
                onClick = {
                    scope.launch {
                        try {
                            app.files.write(file, draft, limits)
                            saved = draft
                            error = ""
                        } catch (e: FileTooLargeException) {
                            error = tr("Too long: ", "বেশি বড়: ") + "${e.size} / ${e.limit}"
                        } catch (e: IOException) {
                            error = tr("Could not save: ", "সেভ হয়নি: ") + e.message
                        }
                    }
                },
                icon = Icons.Rounded.Save,
                primary = true,
                enabled = saved != null && draft != saved && !tooLong,
            )
        }
        HudPanel(tr("Size limit", "সাইজ সীমা")) {
            val chars = snapLimit(limitSlider)
            HudSliderRow(
                title = tr("Characters", "অক্ষর"),
                value = limitSlider,
                range = InstructionFile.LIMIT_RANGE.first.toFloat()..InstructionFile.LIMIT_RANGE.last.toFloat(),
                onValueChange = { limitSlider = it },
                valueText = chars.toString(),
                onValueChangeFinished = {
                    app.scope.launch { app.settings.update { it.copy(fileLimits = file.withLimit(it.fileLimits, chars)) } }
                },
            )
            Text(
                tr(
                    "A worker changes this file only after your permission. Arohi's voice model never writes files. Changes are used from the next connection.",
                    "আপনার অনুমতির পর worker এই ফাইল বদলায়। আরোহীর voice model নিজে ফাইল লেখে না। বদল পরের সংযোগ থেকে কাজ করে।",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
        }
    }
}

private fun snapLimit(value: Float): Int =
    ((value / LIMIT_STEP).roundToInt() * LIMIT_STEP).coerceIn(InstructionFile.LIMIT_RANGE)

/** Shows how much of the file's size limit is used; turns red when the text is too long. */
@Composable
private fun SizeMeter(used: Int, limit: Int) {
    val palette = LocalPalette.current
    val color = if (used > limit) palette.danger else palette.primary
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("Used", "ব্যবহৃত").uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
                modifier = Modifier.weight(1f),
            )
            Text("$used / $limit", style = MaterialTheme.typography.labelMedium, color = color)
        }
        Box(Modifier.fillMaxWidth().height(3.dp).background(palette.primary.copy(alpha = 0.18f))) {
            Box(Modifier.fillMaxWidth((used.toFloat() / limit).coerceIn(0f, 1f)).height(3.dp).background(color))
        }
    }
}
