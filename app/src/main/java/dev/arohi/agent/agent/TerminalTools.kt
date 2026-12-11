package dev.arohi.agent.agent

import dev.arohi.agent.terminal.TerminalShortcutManager
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

const val TERMINAL_TOOLS_OWNER = "terminal"

fun terminalTools(
    shortcutManager: TerminalShortcutManager,
): List<AgentTool> = listOf(
    AgentTool(
        name = "list_terminal_shortcuts",
        description = "List all saved terminal command shortcuts and auto-complete suggestions.",
        parameters = schema(),
        owner = TERMINAL_TOOLS_OWNER,
        readOnly = true,
    ) {
        val list = shortcutManager.getAll()
        ok {
            putJsonArray("shortcuts") {
                list.forEach { add(it) }
            }
        }
    },
    AgentTool(
        name = "add_terminal_shortcut",
        description = "Add a new command shortcut to the terminal suggestions.",
        parameters = schema(
            "command" to str("The terminal command to save (e.g. 'pip --version')"),
            required = listOf("command"),
        ),
        owner = TERMINAL_TOOLS_OWNER,
    ) { args ->
        val command = args.need("command")
        val added = shortcutManager.add(command)
        ok {
            put("command", command)
            put("added", added)
            put("message", if (added) "Shortcut added successfully" else "Shortcut already exists")
        }
    },
    AgentTool(
        name = "remove_terminal_shortcut",
        description = "Remove a command shortcut from the terminal suggestions.",
        parameters = schema(
            "command" to str("The terminal command to remove"),
            required = listOf("command"),
        ),
        owner = TERMINAL_TOOLS_OWNER,
    ) { args ->
        val command = args.need("command")
        val removed = shortcutManager.remove(command)
        ok {
            put("command", command)
            put("removed", removed)
            put("message", if (removed) "Shortcut removed successfully" else "Shortcut was not found")
        }
    },
)
