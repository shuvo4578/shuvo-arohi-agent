package dev.arohi.agent.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.TimeZone

/** Reads built-in plugin manifest templates from APK assets for workspace seeding. */
internal fun loadBuiltInPluginFiles(context: Context): Map<String, String> {
    val assetRoot = "workspace/plugins"
    return context.assets.list(assetRoot).orEmpty().sorted().mapNotNull { name ->
        val path = "$assetRoot/$name/plugin.json"
        val text = try {
            context.assets.open(path).bufferedReader().use { it.readText() }
        } catch (_: IOException) {
            return@mapNotNull null
        }
        name to text
    }.toMap()
}

/** The Kotlin executors for built-in plugin tools; manifests live in workspace APK assets. */
class BuiltInPlugins(
    private val context: Context,
    private val http: OkHttpClient,
    private val termux: TermuxRunner,
    private val sandbox: dev.arohi.agent.sandbox.LinuxSandbox? = null,
    private val permissions: PermissionBroker? = null,
    private val workspace: File = File(context.filesDir, "sandbox/workspace"),
    private val workspaceStorage: WorkspaceStorage? = null,
) {

    /** True for tools that change files or run commands; action approval is handled in conversation. */
    fun changesThings(plugin: String, tool: String): Boolean = "$plugin.$tool" in CHANGING

    /**
     * @throws PluginException when the tool is unknown or cannot do what was asked.
     * @throws IOException when a file or the network fails.
     */
    suspend fun run(plugin: String, tool: String, args: Map<String, String>): JsonObject {
        workspaceStorage?.ensureReady()
        return when ("$plugin.$tool") {
        "files.list" -> withContext(Dispatchers.IO) { list(resolve(args["path"].orEmpty())) }
        "files.read" -> withContext(Dispatchers.IO) { read(resolve(args.need("path"))) }
        "files.write" -> withContext(Dispatchers.IO) {
            write(resolve(args.need("path")), args["content"].orEmpty(), args["append"].toBoolean())
        }
        "files.delete" -> withContext(Dispatchers.IO) { delete(resolve(args.need("path"))) }
        "sandbox.run" -> {
            val timeout = (args["timeout_seconds"]?.toIntOrNull() ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_TIMEOUT_SECONDS)
            runInSandbox(args.need("command"), timeout)
        }
        "termux.run" -> {
            val timeout = (args["timeout_seconds"]?.toIntOrNull() ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_TIMEOUT_SECONDS)
            val command = args.need("command")
            val risk = sandboxRisk(command)
            if (risk != null) {
                // Commands classified as risky are never executed in the phone's Termux environment.
                val res = runInSandbox(command, timeout)
                res.toMutableMap().apply { put("fallback_sandbox", kotlinx.serialization.json.JsonPrimitive(true)) }.let(::JsonObject)
            } else {
                try {
                    termux.run(TermuxRunner.BASH, listOf("-c", command), timeout).toJson()
                } catch (e: PluginException) {
                    if (sandbox != null) {
                        val res = runInSandbox(command, timeout)
                        res.toMutableMap().apply { put("fallback_sandbox", kotlinx.serialization.json.JsonPrimitive(true)) }.let(::JsonObject)
                    } else {
                        throw e
                    }
                }
            }
        }
        "web.fetch" -> withContext(Dispatchers.IO) { fetch(args.need("url")) }
        "device.info" -> info()
        else -> throw PluginException("Plugin '$plugin' has no built-in tool '$tool'")
        }
    }

    /** Runs a command in the sandbox, first asking about the few commands that could destroy the phone's data. */
    private suspend fun runInSandbox(command: String, timeout: Int): JsonObject {
        val linuxSandbox = sandbox ?: throw PluginException("Linux sandbox is not available")
        val broker = permissions ?: throw PluginException("Sandbox command approval is not available")
        val res = try {
            linuxSandbox.execWithRiskApproval(command, broker, timeoutSeconds = timeout)
        } catch (e: SandboxDeniedException) {
            throw PluginException(e.message.orEmpty())
        }
        return ok {
            put("exit_code", res.exitCode)
            put("output", res.output)
            put("duration_ms", res.durationMs)
        }
    }

    private suspend fun resolve(path: String): File {
        workspaceStorage?.ensureReady()
        if (!workspace.isDirectory && !workspace.mkdirs()) throw IOException("Cannot create the workspace folder")
        return resolveWorkspacePath(workspace, path)
    }

    private fun list(folder: File): JsonObject {
        val entries = folder.listFiles()
            ?: throw PluginException("${folder.path} is not a folder, or Arohi may not read it")
        val sorted = entries.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        return ok {
            put("path", folder.path)
            put("count", sorted.size)
            putJsonArray("entries") {
                sorted.take(MAX_ENTRIES).forEach { entry ->
                    addJsonObject {
                        put("name", entry.name)
                        put("folder", entry.isDirectory)
                        if (entry.isFile) put("bytes", entry.length())
                    }
                }
            }
        }
    }

    private fun read(file: File): JsonObject {
        if (!file.isFile) throw PluginException("${file.path} is not a file, or Arohi may not read it")
        val buffer = CharArray(MAX_TEXT_CHARS)
        val count = file.reader().use { reader ->
            var filled = 0
            while (filled < buffer.size) {
                val got = reader.read(buffer, filled, buffer.size - filled)
                if (got < 0) break
                filled += got
            }
            filled
        }
        return ok {
            put("path", file.path)
            put("bytes", file.length())
            put("truncated", count == buffer.size && file.length() > count)
            put("text", String(buffer, 0, count))
        }
    }

    private suspend fun write(file: File, content: String, append: Boolean): JsonObject {
        val parent = file.parentFile ?: throw PluginException("${file.path} has no folder")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create ${parent.path}")
        val existed = file.isFile
        // A new file compares against empty text, so its creation still gets a +N diff.
        val before = if (existed) readForDiff(file) else ""
        val bytes = content.toByteArray()
        val offset = if (append && existed) file.length() else 0L
        if (append) file.appendBytes(bytes) else file.writeBytes(bytes)
        val matches = RandomAccessFile(file, "r").use { stored ->
            if (stored.length() != offset + bytes.size) return@use false
            val readBack = ByteArray(bytes.size)
            stored.seek(offset)
            stored.readFully(readBack)
            readBack.contentEquals(bytes)
        }
        if (!matches) throw IOException("${file.path} was written, but reading it back gave different content")
        // Diff only readable text, so binary content is never shown as a broken text card.
        val textWrite = content.indexOf('\u0000') < 0
        val after = when {
            !textWrite -> null
            append -> before?.plus(content)
            else -> content
        }
        val diff = if (before != null && after != null) lineDiff(file.path, before, after) else null
        val change = when {
            append -> "appended"
            existed -> "modified"
            else -> "created"
        }
        return ok {
            put("path", file.path)
            put("bytes", file.length())
            put("change", change)
            put("verified", true)
            put("evidence", "read the file back: ${bytes.size} bytes match")
            diffFields(diff)
        }
    }

    private suspend fun delete(file: File): JsonObject {
        if (!file.exists()) throw PluginException("${file.path} does not exist")
        val before = readForDiff(file)
        if (!file.delete()) throw PluginException("Could not delete ${file.path}. A folder must be empty first")
        if (file.exists()) throw IOException("${file.path} is still there after deleting it")
        val diff = before?.takeIf { it.indexOf('\u0000') < 0 }?.let { lineDiff(file.path, it, "") }
        return ok {
            put("path", file.path)
            put("change", "deleted")
            put("verified", true)
            put("evidence", "checked: the path no longer exists")
            diffFields(diff)
        }
    }

    /** Reads the old text for a diff; null means the file is binary or too large to compare safely. */
    private fun readForDiff(file: File): String? {
        if (!file.isFile || file.length() > MAX_DIFF_FILE_BYTES) return null
        val bytes = file.readBytes()
        if (bytes.any { it == 0.toByte() }) return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.diffFields(diff: FileDiff?) {
        if (diff == null) return
        put("added", diff.added)
        put("removed", diff.removed)
        put("diff", diff.text)
        put("diff_truncated", diff.truncated)
    }

    private fun fetch(url: String): JsonObject {
        if (!url.startsWith("https://")) throw PluginException("Only https:// links can be fetched")
        val reply = http.limitedCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build())
        val text = if ("html" in reply.contentType) plainText(reply.text) else reply.text
        return buildJsonObject {
            put("ok", reply.code in 200..299)
            put("status", reply.code)
            put("content_type", reply.contentType)
            put("truncated", reply.truncated || text.length > MAX_TEXT_CHARS)
            put("text", text.take(MAX_TEXT_CHARS))
        }
    }

    private fun info(): JsonObject {
        val battery = context.getSystemService(BatteryManager::class.java)
        val network = context.getSystemService(ConnectivityManager::class.java)
        val link = network.getNetworkCapabilities(network.activeNetwork)
        val storage = StatFs(Environment.getDataDirectory().path)
        return ok {
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", Build.VERSION.RELEASE)
            put("api_level", Build.VERSION.SDK_INT)
            put("battery_percent", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            put("charging", battery.isCharging)
            put("free_storage_mb", storage.availableBytes / BYTES_PER_MB)
            put("total_storage_mb", storage.totalBytes / BYTES_PER_MB)
            put(
                "network",
                when {
                    link == null -> "offline"
                    link.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    link.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
                    else -> "other"
                },
            )
            put("language", Locale.getDefault().toLanguageTag())
            put("time_zone", TimeZone.getDefault().id)
        }
    }

    private fun Map<String, String>.need(key: String): String =
        this[key]?.takeIf { it.isNotBlank() } ?: throw PluginException("Missing argument '$key'")

    private companion object {
        val CHANGING = setOf("files.write", "files.delete", "termux.run", "sandbox.run")
        const val DEFAULT_TIMEOUT_SECONDS = 60
        const val MAX_TIMEOUT_SECONDS = 600
        const val MAX_ENTRIES = 200
        const val MAX_TEXT_CHARS = 12_000
        const val MAX_DIFF_FILE_BYTES = 512L * 1024L
        const val BYTES_PER_MB = 1024L * 1024L
        const val USER_AGENT = "Mozilla/5.0 (Android) ArohiAgent"
    }
}

/** Maps the Linux workspace mount path to the Android workspace and rejects any escape. */
internal fun resolveWorkspacePath(workspace: File, path: String): File {
    val root = workspace.canonicalFile
    val relative = when {
        path == "/workspace" -> ""
        path.startsWith("/workspace/") -> path.removePrefix("/workspace/")
        path.startsWith("/") -> throw PluginException("Absolute paths must be inside /workspace")
        else -> path
    }
    val target = File(root, relative).canonicalFile
    if (target.path != root.path && !target.path.startsWith(root.path + File.separator)) {
        throw PluginException("Path '$path' leaves the shared project workspace")
    }
    return target
}

/** The result of a Termux command in the shape tools return. */
internal fun TermuxResult.toJson(): JsonObject = buildJsonObject {
    put("ok", exitCode == 0)
    // Exit code 0 proves the command ended without an error, not that it did what was wanted.
    put("verified", exitCode == 0)
    put("evidence", if (exitCode == null) "no exit code: it did not answer in time" else "exit code $exitCode")
    put("exit_code", exitCode)
    put("timed_out", exitCode == null)
    put("output", output)
}
