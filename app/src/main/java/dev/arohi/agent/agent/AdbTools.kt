package dev.arohi.agent.agent

import dev.arohi.agent.device.AdbException
import dev.arohi.agent.device.DeviceAdb
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val ADB_TOOLS_OWNER = "adb"
private const val DEFAULT_TIMEOUT_SECONDS = 30
private const val MAX_TIMEOUT_SECONDS = 300
private const val MAX_OUTPUT_CHARS = 12_000

/** Lets the agent run shell commands through the phone's own wireless debugging. */
fun adbTools(adb: DeviceAdb): List<AgentTool> = listOf(
    AgentTool(
        name = "adb_shell",
        description = "Run a shell command on this phone as Android's 'shell' user, through wireless debugging. It can do " +
            "what an app cannot: pm, am, settings, dumpsys, input, cmd. It works only after the user has paired the app " +
            "in the Permissions screen and while wireless debugging is on; otherwise it fails and says which is missing. " +
            "'output' and 'exit_code' are what the shell really gave. Exit code 0 means the command ran without error, " +
            "not that it had the wanted effect, so a change is proven only by reading the state back with another command.",
        parameters = schema(
            "command" to str("The shell command"),
            "timeout_seconds" to int("How long to wait for it. Default $DEFAULT_TIMEOUT_SECONDS, at most $MAX_TIMEOUT_SECONDS"),
            required = listOf("command"),
        ),
        owner = ADB_TOOLS_OWNER,
    ) { args ->
        val command = args.need("command").trim()
        if (command.isEmpty()) throw ToolException("The command is empty")
        val seconds = (args.integer("timeout_seconds") ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_TIMEOUT_SECONDS)
        val result = try {
            adb.shell(command, seconds * 1000L)
        } catch (e: AdbException) {
            throw ToolException(e.message ?: "The command could not be run through ADB")
        }
        val problem = when {
            result.timedOut -> "The command did not end within $seconds seconds and was cut off"
            result.exitCode == null -> "The shell reported no exit code, so it is not known how the command ended"
            result.exitCode != 0 -> "The command ended with exit code ${result.exitCode}"
            else -> null
        }
        buildJsonObject {
            put("ok", problem == null)
            if (problem != null) put("error", problem)
            result.exitCode?.let { put("exit_code", it) }
            put("timed_out", result.timedOut)
            put("output", result.output.take(MAX_OUTPUT_CHARS))
            if (result.truncated || result.output.length > MAX_OUTPUT_CHARS) put("output_cut", true)
        }
    },
)
