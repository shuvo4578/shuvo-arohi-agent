package dev.arohi.agent.agent

import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.sandbox.LinuxSandbox
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

private const val MAX_REPLY_BYTES = 512L * 1024L
private const val MAX_REPLY_CHARS = 12_000
private const val DEFAULT_TIMEOUT_SECONDS = 60
private const val MAX_TIMEOUT_SECONDS = 600
private const val TIMEOUT_ARGUMENT = "timeout_seconds"
private val METHODS_WITHOUT_BODY = setOf("GET", "HEAD")
private val METHODS_WITH_BODY = setOf("POST", "PUT", "PATCH", "DELETE")
private val ENVIRONMENT_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val RESERVED_ENVIRONMENT_NAMES = setOf(
    "HOME", "PATH", "USER", "TERM", "TMPDIR", "SKILL_DIR", "PLUGIN_DIR", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR",
)
private val RESERVED_ENVIRONMENT_NAMES_LOWER = RESERVED_ENVIRONMENT_NAMES.map { it.lowercase() }.toSet()

/** `{{argument}}` or `{{secret:NAME}}`. */
private val PLACEHOLDER = Regex("\\{\\{\\s*(secret:)?([A-Za-z0-9_]+)\\s*\\}\\}")

/** The names of the secrets a plugin refers to with `{{secret:NAME}}`; the user saves their values in the app. */
fun PluginManifest.secretNames(): List<String> = secretNames(tools.flatMap { it.run.texts() })

private fun secretNames(texts: List<String>): List<String> = texts
    .flatMap { PLACEHOLDER.findAll(it) }
    .filter { it.groupValues[1].isNotEmpty() }
    .map { it.groupValues[2] }
    .distinct()

/** Where the vault keeps the secret [name] of [plugin]. */
fun pluginSecretKey(plugin: String, name: String) = "plugin.$plugin.$name"

private fun PluginAction.texts(): List<String> = listOf(url, command) + headers.values + environment.values + listOfNotNull(body) + args

/** What a web server answered, cut to a size that is safe to keep in memory. */
internal class HttpReply(val code: Int, val contentType: String, val text: String, val truncated: Boolean)

/** Runs the request and reads at most [MAX_REPLY_BYTES] of the answer. */
internal fun OkHttpClient.limitedCall(request: Request): HttpReply = newCall(request).execute().use { response ->
    val source = response.body.source()
    val truncated = source.request(MAX_REPLY_BYTES + 1)
    val bytes = source.buffer.readByteArray(minOf(source.buffer.size, MAX_REPLY_BYTES))
    val charset = response.body.contentType()?.charset() ?: Charsets.UTF_8
    HttpReply(response.code, response.header("Content-Type").orEmpty(), String(bytes, charset), truncated)
}

/** Reduces an HTML page to the text a reader would see. */
internal fun plainText(html: String): String = html
    .replace(Regex("(?is)<(script|style|noscript|svg|head)\\b.*?</\\1>"), " ")
    .replace(Regex("(?i)<(br|/p|/div|/h[1-6]|/li|/tr)\\s*/?>"), "\n")
    .replace(Regex("<[^>]+>"), " ")
    .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
    .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
    .replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
    .replace(Regex(" ?\\n[ \\n]*"), "\n")
    .trim()

/** Runs one tool of a plugin: built-in Kotlin code, a web request or a Termux command. */
class PluginRunner(
    private val builtIns: BuiltInPlugins,
    private val http: OkHttpClient,
    private val termux: TermuxRunner,
    private val vault: SecretVault,
    private val sandbox: LinuxSandbox? = null,
    private val permissions: PermissionBroker? = null,
    private val workspace: File? = null,
) {
    /** True for tools that change files, run commands or send data; approval is handled in conversation. */
    fun changesThings(plugin: Plugin, tool: PluginToolSpec): Boolean = when (tool.run.type) {
        PluginAction.BUILT_IN -> builtIns.changesThings(plugin.name, tool.name)
        PluginAction.HTTP -> tool.run.method.uppercase() !in METHODS_WITHOUT_BODY
        else -> true
    }

    /** Deletes the secrets saved for [plugin]; call it after the plugin is removed. */
    fun forgetSecrets(plugin: Plugin) =
        plugin.manifest.secretNames().forEach { vault.remove(pluginSecretKey(plugin.name, it)) }

    /**
     * @throws PluginException when the tool cannot do what was asked.
     * @throws IOException when a file or the network fails.
     */
    suspend fun run(plugin: Plugin, tool: PluginToolSpec, args: Map<String, String>): JsonObject {
        val action = tool.run
        if (action.type == PluginAction.BUILT_IN) return builtIns.run(plugin.name, tool.name, args)
        val secrets = secretNames(action.texts())
            .associateWith { name ->
                vault.read(pluginSecretKey(plugin.name, name))?.takeIf { it.isNotEmpty() } ?: throw PluginException(
                    "The secret '$name' of plugin '${plugin.name}' is not saved yet. " +
                        "The user must type it in the Plugins screen: open the plugin and fill in '$name'",
                )
            }
        val values = Values(args, secrets)
        return when (action.type) {
            PluginAction.HTTP -> withContext(Dispatchers.IO) { request(action, values) }
            PluginAction.TERMUX -> {
                val timeout = (args[TIMEOUT_ARGUMENT]?.toIntOrNull() ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_TIMEOUT_SECONDS)
                val command = action.command
                val arguments = action.args.map { values.fill(it) }
                if (sandboxRisk((listOf(command) + arguments).joinToString(" ")) != null) {
                    throw PluginException("Risky Termux plugin commands are blocked; use the sandbox plugin so the app can ask first")
                }
                termux.run(command, arguments, timeout).toJson()
            }
            PluginAction.PYTHON -> runPython(plugin, action, values, args)
            else -> throw PluginException("Tool '${tool.name}' has the unknown type '${action.type}'")
        }
    }

    private suspend fun runPython(
        plugin: Plugin,
        action: PluginAction,
        values: Values,
        args: Map<String, String>,
    ): JsonObject {
        val linux = sandbox ?: throw PluginException("Linux sandbox is not available")
        val broker = permissions ?: throw PluginException("Sandbox command approval is not available")
        val root = workspace ?: throw PluginException("Plugin workspace is not available")
        val pluginFolder = File(root, "plugins/${plugin.name}").canonicalFile
        val script = File(pluginFolder, values.fill(action.command)).canonicalFile
        if (!pluginFolder.isDirectory || !script.isFile || !script.path.startsWith(pluginFolder.path + File.separator)) {
            throw PluginException("Python script '${action.command}' must be a file inside this plugin's workspace folder")
        }
        if (!script.extension.equals("py", ignoreCase = true)) {
            throw PluginException("Python plugin script must use the .py extension")
        }
        val guestPluginRoot = File(root.canonicalFile, "plugins").canonicalFile
        if (!pluginFolder.path.startsWith(guestPluginRoot.path + File.separator)) {
            throw PluginException("Plugin folder is outside the shared project workspace")
        }
        val timeout = (args[TIMEOUT_ARGUMENT]?.toIntOrNull() ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_TIMEOUT_SECONDS)
        val command = buildString {
            append("python3 ").append(shellQuote("/workspace/plugins/${plugin.name}/${script.relativeTo(pluginFolder).invariantSeparatorsPath}"))
            action.args.forEach { append(' ').append(shellQuote(values.fill(it))) }
        }
        val environment = action.environment.mapValues { (_, value) -> values.fill(value) }
        if (environment.keys.any {
                !ENVIRONMENT_NAME.matches(it) ||
                    it.lowercase() in RESERVED_ENVIRONMENT_NAMES_LOWER ||
                    it.startsWith("LD_", ignoreCase = true)
            }) {
            throw PluginException("Python plugin produced an invalid or reserved environment variable name")
        }
        val fullEnvironment = environment + ("PLUGIN_DIR" to "/workspace/plugins/${plugin.name}")
        val result = try {
            linux.execWithRiskApproval(
                command,
                broker,
                timeoutSeconds = timeout,
                workingDir = "/workspace/plugins/${plugin.name}",
                environment = fullEnvironment,
                maxOutputChars = MAX_REPLY_CHARS,
            )
        } catch (error: SandboxDeniedException) {
            throw PluginException(error.message.orEmpty())
        }
        return buildJsonObject {
            put("ok", result.exitCode == 0)
            put("verified", result.exitCode == 0)
            put("exit_code", if (result.timedOut || result.exitCode < 0) kotlinx.serialization.json.JsonNull else JsonPrimitive(result.exitCode))
            put("timed_out", result.timedOut)
            put("evidence", if (result.timedOut) "sandbox timed out" else if (result.exitCode < 0) "sandbox execution failed: ${result.output.take(300)}" else "sandbox exit code ${result.exitCode}")
            put("output", result.output.take(MAX_REPLY_CHARS))
            put("duration_ms", result.durationMs)
        }
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private fun request(action: PluginAction, values: Values): JsonObject {
        val method = action.method.uppercase()
        if (method !in METHODS_WITHOUT_BODY && method !in METHODS_WITH_BODY) {
            throw PluginException("'${action.method}' is not a usable HTTP method")
        }
        val bodyTemplate = action.body.orEmpty()
        val isJson = bodyTemplate.trimStart().let { it.startsWith("{") || it.startsWith("[") }
        val body = values.fill(bodyTemplate) { if (isJson) jsonEscape(it) else it }
        val url = values.fill(action.url) { URLEncoder.encode(it, "UTF-8") }
        val builder = try {
            Request.Builder().url(url).method(method, if (method in METHODS_WITHOUT_BODY) null else body.toRequestBody())
        } catch (e: IllegalArgumentException) {
            throw PluginException("The plugin builds an unusable request: ${e.message}")
        }
        if (isJson && action.headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            builder.header("Content-Type", "application/json")
        }
        try {
            action.headers.forEach { (name, value) -> builder.header(name, values.fill(value)) }
        } catch (e: IllegalArgumentException) {
            throw PluginException("The plugin has an unusable header: ${e.message}")
        }
        val reply = http.limitedCall(builder.build())
        return buildJsonObject {
            put("ok", reply.code in 200..299)
            put("status", reply.code)
            put("evidence", "HTTP status ${reply.code}")
            put("truncated", reply.truncated || reply.text.length > MAX_REPLY_CHARS)
            put("text", reply.text.take(MAX_REPLY_CHARS))
        }
    }

    /** The inside of a JSON string, without the quotes around it. */
    private fun jsonEscape(value: String): String = JsonPrimitive(value).toString().drop(1).dropLast(1)

    /** Fills the placeholders of a template. Secrets go in as they are; arguments pass through [encode]. */
    private class Values(private val args: Map<String, String>, private val secrets: Map<String, String>) {
        fun fill(template: String, encode: (String) -> String = { it }): String = PLACEHOLDER.replace(template) { match ->
            val name = match.groupValues[2]
            if (match.groupValues[1].isNotEmpty()) secrets.getValue(name) else encode(args[name].orEmpty())
        }
    }
}
