package dev.arohi.agent.terminal

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class TerminalShortcutManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _shortcuts = MutableStateFlow<List<String>>(loadFromPrefs())
    val shortcuts: StateFlow<List<String>> = _shortcuts.asStateFlow()

    private fun loadFromPrefs(): List<String> {
        val raw = prefs.getString(KEY_CHIPS, null) ?: return DEFAULT_COMMANDS
        val list = raw.split(DELIMITER).filter { it.isNotBlank() }
        return if (list.isEmpty()) DEFAULT_COMMANDS else list
    }

    private fun saveToPrefs(list: List<String>) {
        prefs.edit().putString(KEY_CHIPS, list.joinToString(DELIMITER)).apply()
        _shortcuts.value = list
    }

    fun getAll(): List<String> = _shortcuts.value

    @Synchronized
    fun add(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return false
        val current = _shortcuts.value.toMutableList()
        if (trimmed !in current) {
            current.add(trimmed)
            saveToPrefs(current)
            return true
        }
        return false
    }

    @Synchronized
    fun remove(command: String): Boolean {
        val trimmed = command.trim()
        val current = _shortcuts.value.toMutableList()
        val removed = current.remove(trimmed)
        if (removed) {
            saveToPrefs(current)
        }
        return removed
    }

    companion object {
        private const val PREFS_NAME = "arohi_terminal_chips"
        private const val KEY_CHIPS = "custom_chips"
        private const val DELIMITER = ";;;"

        val DEFAULT_COMMANDS = listOf(
            "uname -a",
            "ls -la",
            "df -h",
            "whoami",
            "apk update",
            "python3 --version"
        )
    }
}
