package dev.arohi.agent.agent

import dev.arohi.agent.data.ArohiJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException

/** A plugin could not be read, saved or run; the message is safe to show to the user and the model. */
class PluginException(message: String) : Exception(message)

/** The content of a `plugin.json` file: a named group of tools. */
@Serializable
data class PluginManifest(
    val name: String,
    val description: String = "",
    val version: Int = 1,
    val tools: List<PluginToolSpec> = emptyList(),
)

@Serializable
data class PluginToolSpec(
    val name: String,
    val description: String = "",
    /** Argument name to what it means. Every argument is passed as text. */
    val arguments: Map<String, String> = emptyMap(),
    val run: PluginAction,
)

/**
 * How a tool does its work. `{{argument}}` in [url], [headers], [body] and [args] is replaced by the value
 * the agent passed, and `{{secret:NAME}}` by a value the user saved in the app.
 */
@Serializable
data class PluginAction(
    /** [HTTP], [TERMUX], [PYTHON] sandbox script, or [BUILT_IN] for app-provided tools. */
    val type: String,
    val method: String = "GET",
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val environment: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** Full path of the program Termux should run. */
    val command: String = "",
    val args: List<String> = emptyList(),
) {
    companion object {
        const val HTTP = "http"
        const val TERMUX = "termux"
        const val BUILT_IN = "builtin"
        const val PYTHON = "python"
    }
}

class Plugin(val manifest: PluginManifest, val builtIn: Boolean, val active: Boolean) {
    val name: String get() = manifest.name
    val description: String get() = manifest.description
}

/** The built-in plugins plus manifests stored under the shared workspace's plugins folder. */
private val BUILT_IN_PLUGIN_FILES = setOf("files", "sandbox", "termux", "web", "device")
private val WORKSPACE_BUILT_IN_TOOL_NAMES = mapOf(
    "files" to setOf("list", "read", "write", "delete"),
    "sandbox" to setOf("run"),
    "termux" to setOf("run"),
    "web" to setOf("fetch"),
    "device" to setOf("info"),
)

private fun loadBuiltInPlugins(storage: WorkspaceStorage): List<PluginManifest> =
    storage.builtInPlugins.keys.sorted().filter { it in BUILT_IN_PLUGIN_FILES }.mapNotNull { name ->
        val template = storage.builtInPlugins[name] ?: return@mapNotNull null
        val file = File(storage.plugins, "$name/${PluginStore.MANIFEST_FILE}")
        if (!file.isFile) return@mapNotNull null
        try {
            ArohiJson.decodeFromString(PluginManifest.serializer(), file.readText())
                .also { manifest ->
                    if (manifest.name != name || manifest.tools.any { it.run.type != PluginAction.BUILT_IN }) {
                        throw PluginException("Built-in plugin manifest '$name' has an invalid name or action type")
                    }
                    val tools = WORKSPACE_BUILT_IN_TOOL_NAMES.getValue(name)
                    if (manifest.tools.map { it.name }.toSet() != tools) {
                        throw PluginException("Built-in plugin manifest '$name' has an invalid set of tools")
                    }
                }
        } catch (error: SerializationException) {
            throw PluginException("Built-in plugin manifest '$name' is invalid: ${error.message}")
        }
    }

class PluginStore private constructor(
    private val storage: WorkspaceStorage,
    private val builtIns: List<PluginManifest>,
    private val useWorkspaceBuiltIns: Boolean,
) {
    constructor(storage: WorkspaceStorage, builtIns: List<PluginManifest>) : this(storage, builtIns, false)
    constructor(storage: WorkspaceStorage) : this(storage, emptyList(), true)
    private val root = storage.plugins
    private val _changes = MutableStateFlow(0)

    /** Increases whenever a plugin is added, changed, switched or removed. */
    val changes: StateFlow<Int> = _changes

    /** Every plugin available to the agent: app-provided tools plus workspace plugins. */
    suspend fun list(): List<Plugin> = withContext(Dispatchers.IO) {
        storage.ensureReady()
        val manifests = if (useWorkspaceBuiltIns) loadBuiltInPlugins(storage) else builtIns
        manifests.map { Plugin(it, builtIn = true, active = isOn(it.name)) } + workspacePluginsOnDisk()
    }

    /** Every plugin shown in the Plugins screen: built-ins plus workspace plugins. */
    suspend fun workspacePlugins(): List<Plugin> = withContext(Dispatchers.IO) {
        storage.ensureReady()
        val manifests = if (useWorkspaceBuiltIns) loadBuiltInPlugins(storage) else builtIns
        manifests.map { Plugin(it, builtIn = true, active = isOn(it.name)) } + workspacePluginsOnDisk()
    }

    private fun workspacePluginsOnDisk(): List<Plugin> =
        root.listFiles().orEmpty()
            .filter {
                it.name !in BUILT_IN_PLUGIN_FILES &&
                    !it.name.endsWith(OFF_SUFFIX) &&
                    !it.name.startsWith(".") &&
                    File(it, MANIFEST_FILE).isFile
            }
            .sortedBy { it.name }
            .map { read(it) }

    suspend fun get(name: String): Plugin? = list().firstOrNull { it.name == name }

    /**
     * Reads and checks the text of a `plugin.json`.
     * @throws PluginException when it is not a usable plugin.
     */
    fun parse(text: String): PluginManifest {
        val manifest = try {
            ArohiJson.decodeFromString(PluginManifest.serializer(), text)
        } catch (e: SerializationException) {
            throw PluginException("The plugin.json is not valid: ${e.message?.lineSequence()?.firstOrNull()}")
        }
        if (!NAME.matches(manifest.name)) {
            throw PluginException("A plugin name is 1 to $MAX_NAME lowercase letters, digits or dashes, e.g. 'weather'")
        }
        if (isBuiltInName(manifest.name)) throw PluginException("'${manifest.name}' is a built-in plugin")
        if (manifest.tools.isEmpty()) throw PluginException("The plugin has no tools")
        manifest.tools.forEach { check(it) }
        if (manifest.tools.distinctBy { it.name }.size != manifest.tools.size) {
            throw PluginException("Two tools of the plugin have the same name")
        }
        return manifest
    }

    /**
     * Adds the plugin or replaces the one with the same name; the version goes up by one on every change.
     * @throws IOException when the file cannot be written.
     */
    suspend fun save(manifest: PluginManifest): Plugin = withContext(Dispatchers.IO) {
        storage.ensureReady()
        val folder = File(root, manifest.name)
        val file = File(folder, MANIFEST_FILE)
        val oldVersion = if (file.isFile) read(folder).manifest.version else 0
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create ${folder.path}")
        file.writeText(ArohiJson.encodeToString(PluginManifest.serializer(), manifest.copy(version = oldVersion + 1)))
        changed()
        read(folder)
    }

    /** Returns false when the plugin is unknown. */
    suspend fun setActive(name: String, active: Boolean): Boolean {
        storage.ensureReady()
        if (get(name) == null) return false
        withContext(Dispatchers.IO) {
            val marker = File(root, name + OFF_SUFFIX)
            if (active) {
                if (marker.exists() && !marker.delete()) throw IOException("Cannot switch on '$name'")
            } else {
                if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create ${root.path}")
                marker.writeText("")
            }
        }
        changed()
        return true
    }

    /**
     * Deletes an added plugin. Returns false when the plugin is unknown.
     * @throws PluginException for a built-in plugin, which can only be switched off.
     */
    suspend fun remove(name: String): Boolean = withContext(Dispatchers.IO) {
        storage.ensureReady()
        if (isBuiltInName(name)) throw PluginException("'$name' is built in. It can be switched off, not removed")
        val folder = File(root, name)
        if (!NAME.matches(name) || !File(folder, MANIFEST_FILE).isFile) return@withContext false
        if (!folder.deleteRecursively()) throw IOException("Could not delete every file of '$name'")
        File(root, name + OFF_SUFFIX).delete()
        changed()
        true
    }

    /** A plugin whose file cannot be read is still listed, without tools, so the user can see and remove it. */
    private fun read(folder: File): Plugin {
        val manifest = try {
            ArohiJson.decodeFromString(PluginManifest.serializer(), File(folder, MANIFEST_FILE).readText())
                .copy(name = folder.name)
        } catch (e: SerializationException) {
            PluginManifest(folder.name, "Broken plugin.json: ${e.message?.lineSequence()?.firstOrNull()}")
        }
        return Plugin(manifest, builtIn = false, active = isOn(folder.name))
    }

    private fun isBuiltInName(name: String): Boolean =
        if (useWorkspaceBuiltIns) name in BUILT_IN_PLUGIN_FILES else builtIns.any { it.name == name }

    private fun isOn(name: String) = !File(root, name + OFF_SUFFIX).exists()

    private fun check(tool: PluginToolSpec) {
        if (!TOOL_NAME.matches(tool.name)) {
            throw PluginException("Tool name '${tool.name}' must be lowercase letters, digits or underscores")
        }
        when (tool.run.type) {
            PluginAction.HTTP -> {
                if (!tool.run.url.startsWith(HTTPS)) {
                    throw PluginException("Tool '${tool.name}' needs a url that starts with $HTTPS")
                }
                // A fixed host keeps the plugin's secrets from being sent to a server the agent picked.
                if ("{{" in tool.run.url.removePrefix(HTTPS).substringBefore('/').substringBefore('?')) {
                    throw PluginException("Tool '${tool.name}' must have a fixed host in its url; use {{...}} only after it")
                }
            }
            PluginAction.TERMUX -> if (!tool.run.command.startsWith("/")) {
                throw PluginException("Tool '${tool.name}' needs the full path of a command, e.g. /data/data/com.termux/files/usr/bin/bash")
            }
            PluginAction.PYTHON -> {
                if (tool.run.command.isBlank()) {
                    throw PluginException("Tool '${tool.name}' needs command to name a Python script inside its plugin folder")
                }
                if (tool.run.command.startsWith("/") || tool.run.command.split('/').any { it == ".." }) {
                    throw PluginException("Tool '${tool.name}' command must stay inside its plugin folder")
                }
                val invalidEnvironment = tool.run.environment.keys.firstOrNull {
                    !ENVIRONMENT_NAME.matches(it) || it.lowercase() in RESERVED_ENVIRONMENT_NAMES_LOWER || it.startsWith("LD_", ignoreCase = true)
                }
                if (invalidEnvironment != null) {
                    throw PluginException("Tool '${tool.name}' has invalid or reserved environment variable '$invalidEnvironment'")
                }
            }
            else -> throw PluginException("Tool '${tool.name}' has type '${tool.run.type}'. Use '${PluginAction.HTTP}', '${PluginAction.TERMUX}' or '${PluginAction.PYTHON}'")
        }
    }

    private fun changed() = _changes.update { it + 1 }

    companion object {
        const val MANIFEST_FILE = "plugin.json"
        const val MAX_NAME = 48
        private const val OFF_SUFFIX = ".off"
        private const val HTTPS = "https://"
        private val NAME = Regex("[a-z0-9][a-z0-9-]{0,${MAX_NAME - 1}}")
        private val TOOL_NAME = Regex("[a-z][a-z0-9_]{0,47}")
        private val ENVIRONMENT_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val RESERVED_ENVIRONMENT_NAMES = setOf(
            "HOME", "PATH", "USER", "TERM", "TMPDIR", "SKILL_DIR", "PLUGIN_DIR", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR",
        )
        private val RESERVED_ENVIRONMENT_NAMES_LOWER = RESERVED_ENVIRONMENT_NAMES.map { it.lowercase() }.toSet()
    }
}
