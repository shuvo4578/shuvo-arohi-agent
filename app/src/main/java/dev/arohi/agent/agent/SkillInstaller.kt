package dev.arohi.agent.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/** Fetches a skill from GitHub, any web link or a path on the phone, and stores it. */
class SkillInstaller(private val http: OkHttpClient, private val skills: SkillStore) {

    /** A skill that was fetched but not stored yet, so the user can be asked first. */
    class Fetched(val name: String, val description: String, val files: Map<String, String>)

    /**
     * @throws SkillException when the source holds no usable skill.
     * @throws IOException when the network or the storage fails.
     */
    suspend fun fetch(source: String): Fetched = withContext(Dispatchers.IO) {
        val place = source.trim()
        val github = GITHUB_LINK.matchEntire(place)
        val files = when {
            github != null && github.groupValues[3] == "blob" ->
                mapOf(SkillStore.SKILL_FILE to download(rawLink(github)))
            github != null -> githubFolder(github)
            place.startsWith("https://") -> mapOf(SkillStore.SKILL_FILE to download(place))
            place.startsWith("/") -> localFiles(File(place))
            else -> throw SkillException("Give a GitHub link, an https link to a SKILL.md file or a path that starts with /")
        }
        val text = files[SkillStore.SKILL_FILE] ?: throw SkillException("The source has no ${SkillStore.SKILL_FILE}")
        val header = SkillFile.parse(text)
        val fallback = place.trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
        val name = SkillStore.nameFrom(header.scalar("name")).ifEmpty { SkillStore.nameFrom(fallback) }
        if (name.isEmpty()) throw SkillException("The skill has no usable name")
        Fetched(name, header.scalar("description"), files)
    }

    /** Stores what [fetch] returned. Same errors as [SkillStore.import]. */
    suspend fun store(fetched: Fetched): Skill = skills.import(fetched.name, fetched.files)

    private fun rawLink(link: MatchResult): String {
        val (owner, repo, _, rest) = link.destructured
        return "https://raw.githubusercontent.com/$owner/$repo/$rest"
    }

    /** Reads a folder through the GitHub contents API. Branch names that contain a slash are not supported. */
    private fun githubFolder(link: MatchResult): Map<String, String> {
        val (owner, repo, _, rest) = link.destructured
        val branch = rest.substringBefore('/')
        val path = rest.substringAfter('/', "").trimEnd('/')
        val files = LinkedHashMap<String, String>()
        collect("https://api.github.com/repos/$owner/$repo/contents/$path".trimEnd('/'), branch, "", 0, files)
        return files
    }

    private fun collect(url: String, branch: String, prefix: String, depth: Int, into: MutableMap<String, String>) {
        val listing = try {
            Json.parseToJsonElement(download(if (branch.isEmpty()) url else "$url?ref=$branch"))
        } catch (e: SerializationException) {
            throw SkillException("GitHub sent an unreadable answer")
        }
        val entries = listing as? JsonArray ?: throw SkillException("The GitHub link is not a folder")
        for (entry in entries) {
            val item = entry as? JsonObject ?: continue
            val name = (item["name"] as? JsonPrimitive)?.content ?: continue
            when ((item["type"] as? JsonPrimitive)?.content) {
                "dir" -> if (depth < MAX_DEPTH) collect("$url/$name", branch, "$prefix$name/", depth + 1, into)
                "file" -> {
                    val link = (item["download_url"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                    val size = (item["size"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                    if (size > MAX_FILE_BYTES) continue
                    if (into.size >= MAX_FILES) throw SkillException("The skill has more than $MAX_FILES files")
                    into[prefix + name] = download(link)
                }
            }
        }
    }

    private fun download(url: String): String =
        http.newCall(Request.Builder().url(url).header("Accept", "application/vnd.github+json, */*").build())
            .execute().use { response ->
                if (!response.isSuccessful) throw SkillException("Could not download $url (HTTP ${response.code})")
                val bytes = response.body.bytes()
                if (bytes.size > MAX_FILE_BYTES) throw SkillException("$url is larger than ${MAX_FILE_BYTES / 1024} KB")
                bytes.decodeToString()
            }

    private fun localFiles(source: File): Map<String, String> {
        if (!source.exists()) throw SkillException("${source.path} does not exist or the app may not read it")
        if (source.isFile) return mapOf(SkillStore.SKILL_FILE to source.readText())
        val files = source.walkTopDown().maxDepth(MAX_DEPTH + 1)
            .filter { it.isFile && it.length() <= MAX_FILE_BYTES }.toList()
        if (files.size > MAX_FILES) throw SkillException("The skill has more than $MAX_FILES files")
        return files.associate { it.relativeTo(source).path to it.readText() }
    }

    private companion object {
        const val MAX_FILES = 40
        const val MAX_FILE_BYTES = 200 * 1024
        const val MAX_DEPTH = 3

        /** owner, repo, `tree` or `blob`, then branch and path. */
        val GITHUB_LINK = Regex("https://github\\.com/([^/]+)/([^/]+?)(?:\\.git)?(?:/(tree|blob)/(.+))?/?")
    }
}
