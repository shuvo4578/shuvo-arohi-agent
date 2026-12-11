package dev.arohi.agent.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/** Fetches a `plugin.json` from GitHub, an https link or the phone, so the user can be asked before it is saved. */
class PluginInstaller(private val http: OkHttpClient, private val plugins: PluginStore) {
    /**
     * @throws PluginException when the source holds no usable plugin.
     * @throws IOException when the network or the storage fails.
     */
    suspend fun fetch(source: String): PluginManifest = withContext(Dispatchers.IO) {
        val place = source.trim()
        val github = GITHUB_LINK.matchEntire(place)
        val text = when {
            github != null -> download(rawLink(github))
            place.startsWith("https://") -> download(place)
            place.startsWith("/") -> local(File(place))
            else -> throw PluginException(
                "Give a GitHub link, an https link to a ${PluginStore.MANIFEST_FILE} file or a path that starts with /",
            )
        }
        plugins.parse(text)
    }

    /** A repository link means the file in its root, a folder link the file in that folder. */
    private fun rawLink(link: MatchResult): String {
        val (owner, repo, kind, rest) = link.destructured
        val path = when (kind) {
            "blob" -> rest
            "tree" -> "${rest.trimEnd('/')}/${PluginStore.MANIFEST_FILE}"
            else -> "HEAD/${PluginStore.MANIFEST_FILE}"
        }
        return "https://raw.githubusercontent.com/$owner/$repo/$path"
    }

    private fun download(url: String): String {
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            throw PluginException("$url is not a usable link: ${e.message}")
        }
        val reply = http.limitedCall(request)
        if (reply.code !in 200..299) throw PluginException("Could not download $url (HTTP ${reply.code})")
        if (reply.truncated) throw PluginException("$url is too large to be a ${PluginStore.MANIFEST_FILE}")
        return reply.text
    }

    private fun local(source: File): String {
        val file = if (source.isDirectory) File(source, PluginStore.MANIFEST_FILE) else source
        if (!file.isFile) throw PluginException("${file.path} does not exist or the app may not read it")
        if (file.length() > MAX_FILE_BYTES) throw PluginException("${file.path} is too large to be a ${PluginStore.MANIFEST_FILE}")
        return file.readText()
    }

    private companion object {
        const val MAX_FILE_BYTES = 200 * 1024

        /** owner, repo, `tree` or `blob`, then branch and path. */
        val GITHUB_LINK = Regex("https://github\\.com/([^/]+)/([^/]+?)(?:\\.git)?(?:/(tree|blob)/(.+))?/?")
    }
}
