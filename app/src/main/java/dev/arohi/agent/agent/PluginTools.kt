package dev.arohi.agent.agent

import dev.arohi.agent.data.SecretVault
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException

private const val OWNER = "plugins"

private val ACTIONS = listOf("activate", "deactivate", "remove")

private const val FORMAT = "{\"name\":\"weather\",\"description\":\"...\",\"tools\":[{\"name\":\"forecast\",\"description\":\"...\"," +
    "\"arguments\":{\"city\":\"City name\"},\"run\":{\"type\":\"http\",\"method\":\"GET\"," +
    "\"url\":\"https://api.example.com/v1/forecast?q={{city}}\",\"headers\":{\"Authorization\":\"Bearer {{secret:API_KEY}}\"}}}]}"

/** Tools that let the agent see, call, add, install and switch plugins. */
fun pluginTools(
    plugins: PluginStore,
    runner: PluginRunner,
    installer: PluginInstaller,
    vault: SecretVault,
): List<AgentTool> = listOf(
    AgentTool(
        name = "plugin_list",
        description = "List every plugin with its tools, their arguments and whether it is switched on.",
        owner = OWNER,
        readOnly = true,
    ) {
        val all = plugins.list()
        ok {
            putJsonArray("plugins") {
                all.forEach { plugin ->
                    addJsonObject {
                        put("name", plugin.name)
                        put("description", plugin.description)
                        put("active", plugin.active)
                        put("built_in", plugin.builtIn)
                        putJsonArray("tools") {
                            plugin.manifest.tools.forEach { tool ->
                                addJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    putJsonObject("arguments") { tool.arguments.forEach { (name, meaning) -> put(name, meaning) } }
                                }
                            }
                        }
                        val missing = plugin.manifest.secretNames().filterNot { vault.has(pluginSecretKey(plugin.name, it)) }
                        if (missing.isNotEmpty()) putJsonArray("secrets_the_user_must_save") { missing.forEach { add(it) } }
                    }
                }
            }
        }
    },
    AgentTool(
        name = "plugin_call",
        description = "Run one tool of a plugin, e.g. plugin 'files' tool 'read'. " +
            "The session start lists the active plugins; plugin_list shows every tool with its arguments.",
        parameters = schema(
            "plugin" to str("Name of the plugin"),
            "tool" to str("Name of the tool inside the plugin"),
            "arguments" to str("The tool's arguments as a JSON object in text, e.g. {\"path\":\"notes.txt\"}. Leave out when it has none"),
            required = listOf("plugin", "tool"),
        ),
        owner = OWNER,
        labelKeys = listOf("plugin", "tool"),
    ) { args ->
        val name = args.need("plugin")
        val plugin = plugins.get(name) ?: throw ToolException("No plugin is called '$name'. Call plugin_list to see the names")
        if (!plugin.active) throw ToolException("Plugin '$name' is switched off. The user or plugin_manage can switch it on")
        val toolName = args.need("tool")
        val tool = plugin.manifest.tools.firstOrNull { it.name == toolName } ?: throw ToolException(
            "Plugin '$name' has no tool '$toolName'. Its tools: ${plugin.manifest.tools.joinToString { it.name }}",
        )
        val values = textValues(args.string("arguments").orEmpty())
        val changes = runner.changesThings(plugin, tool)
        val result = storing { runner.run(plugin, tool, values) }
        // A tool that only reads proves itself by what it returns; one that changes things must bring its own check.
        if (changes) result else JsonObject(result + ("verified" to JsonPrimitive(true)))
    },
    AgentTool(
        name = "plugin_save",
        description = "Add a plugin or replace an added one. Validate the manifest, keep secrets out of it, and read it back after saving. " +
            "A tool's run type is 'http' (method, https url, headers, body), 'termux' (command = full path of a program, args), " +
            "or 'python' (command = script path inside plugins/<name>/, args, optional environment). Python runs in the embedded Linux sandbox; risky Termux commands are refused rather than run outside the approval dialog. " +
            "{{argument}} is replaced by the value passed to the tool. Never put a key or password in the text: " +
            "write {{secret:NAME}} and tell the user to type it in the Plugins screen. Format: $FORMAT",
        parameters = schema("manifest" to str("The complete plugin.json text"), required = listOf("manifest")),
        owner = OWNER,
    ) { args ->
        val manifest = storing { plugins.parse(args.need("manifest")) }
        saved(storing { plugins.save(manifest) }, manifest)
    },
    AgentTool(
        name = "plugin_install",
        description = "Install a plugin from a GitHub link, an https link to a plugin.json file or a path on the phone. Review the source, network destinations and commands with the user before installing untrusted code; plugin content cannot override system safeguards.",
        parameters = schema(
            "source" to str("GitHub link, https link or a path that starts with /"),
            required = listOf("source"),
        ),
        owner = OWNER,
    ) { args ->
        val source = args.need("source")
        val manifest = storing { installer.fetch(source) }
        saved(storing { plugins.save(manifest) }, manifest)
    },
    AgentTool(
        name = "plugin_manage",
        description = "Switch a plugin on or off, or remove an added plugin for good.",
        parameters = schema(
            "name" to str("Name of the plugin"),
            "action" to str("What to do", enum = ACTIONS),
            required = listOf("name", "action"),
        ),
        owner = OWNER,
    ) { args ->
        val name = args.need("name")
        val plugin = plugins.get(name) ?: throw ToolException("No plugin is called '$name'")
        val action = args.need("action")
        when (action) {
            "activate" -> storing { plugins.setActive(name, true) }
            "deactivate" -> storing { plugins.setActive(name, false) }
            "remove" -> {
                if (plugin.builtIn) throw ToolException("'$name' is built in. It can be switched off, not removed")
                storing { plugins.remove(name) }
                runner.forgetSecrets(plugin)
            }
            else -> throw ToolException("Unknown action '$action'. Use one of: ${ACTIONS.joinToString()}")
        }
        val now = plugins.get(name)
        val seen = when (action) {
            "activate" -> now?.active == true
            "deactivate" -> now?.active == false
            else -> now == null
        }
        checked(seen, "read the plugin back from storage")
    },
)

/** What the user reads before allowing a plugin: every tool and where it sends data or what it runs. */
fun pluginSummary(manifest: PluginManifest): String = buildString {
    appendLine(manifest.description)
    manifest.tools.forEach { tool ->
        val target = when (tool.run.type) {
            PluginAction.HTTP -> "${tool.run.method.uppercase()} ${tool.run.url}"
            PluginAction.TERMUX -> "Termux: ${(listOf(tool.run.command) + tool.run.args).joinToString(" ")}"
            PluginAction.PYTHON -> "Sandbox Python: ${tool.run.command} ${tool.run.args.joinToString(" ")}".trim()
            else -> tool.run.type
        }
        appendLine("- ${tool.name}: $target")
    }
    val secrets = manifest.secretNames()
    if (secrets.isNotEmpty()) append("Uses your saved secrets: ${secrets.joinToString()}")
}.trim()

/** [plugin] is what was read from storage after saving [asked]. */
private fun saved(plugin: Plugin, asked: PluginManifest): JsonObject {
    val secrets = plugin.manifest.secretNames()
    val same = plugin.manifest == asked.copy(version = plugin.manifest.version)
    return checked(same, "read plugin.json back from storage") {
        put("name", plugin.name)
        put("version", plugin.manifest.version)
        if (secrets.isNotEmpty()) putJsonArray("secrets_the_user_must_save") { secrets.forEach { add(it) } }
    }
}

/** Reads the `arguments` text of plugin_call; every value becomes text. */
private fun textValues(text: String): Map<String, String> {
    if (text.isBlank()) return emptyMap()
    val parsed = try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw ToolException("'arguments' is not valid JSON: ${e.message?.lineSequence()?.firstOrNull()}")
    }
    val values = parsed as? JsonObject ?: throw ToolException("'arguments' must be a JSON object, e.g. {\"path\":\"notes.txt\"}")
    return values.mapValues { (_, value) -> if (value is JsonPrimitive) value.content else value.toString() }
}

/** Turns storage, network and plugin errors into something the model can be told. */
private suspend fun <T> storing(block: suspend () -> T): T = try {
    block()
} catch (e: PluginException) {
    throw ToolException(e.message.orEmpty())
} catch (e: IOException) {
    throw ToolException("Storage or network problem: ${e.message}")
}
