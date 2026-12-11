package dev.arohi.agent.ui.screens

import androidx.compose.runtime.Composable
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.ui.Section

/** Shows the screen that belongs to a drawer section. */
@Composable
fun SectionScreen(section: Section, app: ArohiApp, settings: AppSettings, onBack: () -> Unit) {
    when (section) {
        Section.TERMINAL -> TerminalScreen(app, onBack)
        Section.SETTINGS -> SettingsScreen(app, settings, onBack)
        Section.PLUGINS -> PluginsScreen(app, onBack)
        Section.SKILLS -> SkillsScreen(app, onBack)
        Section.MEMORY -> MemoryScreen(app, settings, onBack)
        Section.SESSIONS -> SessionsScreen(app, onBack)
        Section.CRON -> CronScreen(app, onBack)
        Section.WORKERS -> WorkersScreen(app, onBack)
        Section.MONITOR -> MonitorScreen(app, settings, onBack)
        Section.PERMISSIONS -> PermissionsScreen(app, onBack)
        Section.MODELS -> ModelsScreen(app, settings, onBack)
    }
}
