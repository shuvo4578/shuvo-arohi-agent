package dev.arohi.agent.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.SkillStore
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
internal fun LessonsList(app: ArohiApp, modifier: Modifier) {
    val version by app.lessons.changes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var lessons by remember { mutableStateOf(emptyList<dev.arohi.agent.data.Lesson>()) }
    var seed by remember { mutableStateOf<dev.arohi.agent.data.Lesson?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(version) { lessons = app.lessons.list() }
    if (lessons.isEmpty()) {
        EmptyHint(tr("No verified lessons yet", "এখনও যাচাইকৃত শিক্ষা নেই"))
    } else {
        LazyColumn(modifier.fillMaxWidth().navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(lessons, key = { it.id }) { lesson ->
                val palette = LocalPalette.current
                Column(Modifier.fillMaxWidth().glass(ChipShape, strength = 0.7f).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(lesson.trigger, style = MaterialTheme.typography.titleSmall, color = palette.primary)
                    Text(tr("Mistake: ", "ভুল: ") + lesson.mistake, color = palette.onSurface)
                    Text(tr("Fix: ", "সমাধান: ") + lesson.fix, color = palette.onSurface)
                    Text(lesson.evidence, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    HudButton(tr("Create Skill", "স্কিল তৈরি করুন"), { seed = lesson }, color = palette.secondary)
                    HudIconButton(Icons.Rounded.Delete, tr("Delete", "মুছুন"), { scope.launch { app.lessons.delete(lesson.id) } }, tint = palette.danger)
                }
            }
        }
    }
    seed?.let { lesson ->
        val palette = LocalPalette.current
        val name = remember(lesson.id) { skillName(lesson.trigger) }
        HudDialog(
            title = tr("Create a draft skill?", "খসড়া স্কিল তৈরি করবেন?"),
            onDismiss = { seed = null },
            accent = palette.secondary,
            buttons = {
                HudButton(tr("Cancel", "বাতিল"), { seed = null }, color = palette.muted)
                HudButton(tr("Create", "তৈরি করুন"), {
                    scope.launch {
                        try {
                            if (app.skills.get(name) != null) {
                                problem = tr("A skill with this name already exists", "এই নামে স্কিল আগে থেকেই আছে")
                            } else {
                                app.skills.save(name, lessonDescription(lesson), listOf(lesson.trigger), skillInstructions(lesson))
                                seed = null
                            }
                        } catch (e: Exception) {
                            if (e is IOException || e is dev.arohi.agent.agent.SkillException) {
                                problem = e.message ?: tr("The skill could not be saved", "স্কিল সংরক্ষণ করা যায়নি")
                            } else {
                                throw e
                            }
                        }
                    }
                }, primary = true)
            },
        ) {
            Text(tr("A skill named ", "নামের স্কিল: ") + name, color = palette.onSurface)
            Text(lesson.trigger, style = MaterialTheme.typography.bodySmall, color = palette.muted)
        }
    }
    problem?.let { message ->
        val palette = LocalPalette.current
        HudDialog(
            title = tr("Skill not saved", "স্কিল সংরক্ষিত হয়নি"),
            onDismiss = { problem = null },
            accent = palette.danger,
            buttons = { HudButton(tr("Close", "বন্ধ"), { problem = null }, color = palette.muted) },
        ) {
            Text(message, color = palette.onSurface)
        }
    }
}

/** A safe skill name from the lesson's trigger: lowercase ASCII words joined with dashes. */
internal fun skillName(trigger: String): String = SkillStore.nameFrom(trigger).ifBlank { "lesson-skill" }

internal fun lessonDescription(lesson: dev.arohi.agent.data.Lesson): String =
    "Use when ${lesson.trigger}. Avoid: ${lesson.mistake}"

internal fun skillInstructions(lesson: dev.arohi.agent.data.Lesson): String = buildString {
    append("# ").append(lesson.trigger).append("\n\n")
    append("## Mistake\n\n").append(lesson.mistake).append("\n\n")
    append("## Fix\n\n").append(lesson.fix).append("\n\n")
    append("## Evidence\n\n").append(lesson.evidence).append('\n')
}
