package dev.arohi.agent.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** A skill could not be read, saved or run; the message is safe to show to the user and the model. */
class SkillException(message: String) : Exception(message)

/** A capability made of instructions (SKILL.md) plus optional scripts, a pre-script and a .env file. */
data class Skill(
    /** The folder name, which is also how the agent refers to the skill. */
    val name: String,
    val description: String,
    val version: Int,
    val triggers: List<String>,
    /** The whole SKILL.md file. */
    val text: String,
    val active: Boolean,
    /** Every other file of the skill, as paths relative to its folder. */
    val files: List<String>,
)

/** The frontmatter fields and the markdown body of a SKILL.md file. */
class SkillFile(val fields: Map<String, String>, val body: String) {
    fun scalar(key: String): String = fields[key].orEmpty().unquote()

    fun list(key: String): List<String> =
        fields[key].orEmpty().removePrefix("[").removeSuffix("]").split(',').map { it.unquote() }.filter { it.isNotEmpty() }

    private fun String.unquote(): String = trim().removeSurrounding("\"").removeSurrounding("'").trim()

    companion object {
        private val KEY_LINE = Regex("^([A-Za-z_][\\w-]*):\\s*(.*)$")
        private val BLOCK_MARKS = setOf(">", "|", ">-", "|-")

        /** Reads the small part of YAML that skill files use: scalars, folded text and lists. */
        fun parse(text: String): SkillFile {
            val lines = text.replace("\r\n", "\n").lines()
            if (lines.firstOrNull()?.trim() != "---") return SkillFile(emptyMap(), text.trim())
            val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" }
                ?: return SkillFile(emptyMap(), text.trim())

            val fields = LinkedHashMap<String, String>()
            var key: String? = null
            for (line in lines.subList(1, end)) {
                val match = if (line.startsWith(" ") || line.startsWith("\t")) null else KEY_LINE.find(line)
                val current = key
                if (match != null) {
                    val value = match.groupValues[2].trim()
                    key = match.groupValues[1]
                    fields[match.groupValues[1]] = if (value in BLOCK_MARKS) "" else value
                } else if (current != null && line.isNotBlank()) {
                    val part = line.trim()
                    val old = fields.getValue(current)
                    fields[current] = when {
                        !part.startsWith("- ") -> "$old $part".trim()
                        old.isEmpty() -> part.drop(2)
                        else -> old + ", " + part.drop(2)
                    }
                }
            }
            return SkillFile(fields, lines.drop(end + 1).joinToString("\n").trim())
        }
    }
}

/** Skills stored in individual folders under the shared project workspace. */
class SkillStore(private val storage: WorkspaceStorage) {
    private val root = storage.skills
    internal val workspaceRoot: File get() = storage.root
    private val _changes = MutableStateFlow(0)

    /** Increases whenever a skill is added, changed, switched or removed. */
    val changes: StateFlow<Int> = _changes

    /** Every skill, by name. */
    suspend fun list(): List<Skill> = withContext(Dispatchers.IO) {
        storage.ensureReady()
        root.listFiles().orEmpty().filter { File(it, SKILL_FILE).isFile }.sortedBy { it.name }.map { read(it) }
    }

    suspend fun get(name: String): Skill? = withContext(Dispatchers.IO) {
        storage.ensureReady()
        folderOrNull(name)?.let { read(it) }
    }

    /**
     * Creates the skill or replaces its SKILL.md; the version goes up by one on every change.
     * @throws SkillException when the name is not usable.
     * @throws IOException when the file cannot be written.
     */
    suspend fun save(name: String, description: String, triggers: List<String>, instructions: String): Skill =
        withContext(Dispatchers.IO) {
            storage.ensureReady()
            val folder = folder(name)
            val old = File(folder, SKILL_FILE).takeIf { it.isFile }?.let { read(folder) }
            val text = buildString {
                append("---\nname: ").append(name)
                append("\ndescription: ").append(description.lines().joinToString(" ") { it.trim() }.trim())
                append("\nversion: ").append((old?.version ?: 0) + 1)
                val clean = triggers.map { it.replace(",", " ").trim() }.filter { it.isNotEmpty() }
                if (clean.isNotEmpty()) append("\ntriggers: [").append(clean.joinToString(", ")).append("]")
                append("\n---\n\n").append(instructions.trim()).append('\n')
            }
            write(File(folder, SKILL_FILE), text)
            changed()
            read(folder)
        }

    /**
     * Adds or replaces one file of an existing skill, e.g. `scripts/run.sh`, `pre.sh` or `.env`.
     * @throws SkillException when the skill is unknown or the path leaves the skill's folder.
     * @throws IOException when the file cannot be written.
     */
    suspend fun writeFile(name: String, path: String, content: String) = withContext(Dispatchers.IO) {
        storage.ensureReady()
        val folder = folderOrNull(name) ?: throw SkillException("No skill is called '$name'")
        write(fileIn(folder, path), content)
        changed()
    }

    /** The content of one file of a skill, or null when the skill or the file does not exist. */
    suspend fun readFile(name: String, path: String): String? = withContext(Dispatchers.IO) {
        storage.ensureReady()
        folderOrNull(name)?.let { fileIn(it, path) }?.takeIf { it.isFile }?.readText()
    }

    /**
     * Stores a skill that came from outside. [files] maps relative paths to contents and must hold SKILL.md.
     * @throws SkillException when there is no SKILL.md, the name is not usable or a path leaves the folder.
     * @throws IOException when a file cannot be written.
     */
    suspend fun import(name: String, files: Map<String, String>): Skill = withContext(Dispatchers.IO) {
        storage.ensureReady()
        if (SKILL_FILE !in files) throw SkillException("The source has no $SKILL_FILE")
        val folder = folder(name)
        files.forEach { (path, content) -> write(fileIn(folder, path), content) }
        changed()
        read(folder)
    }

    /** Returns false when the skill is unknown. */
    suspend fun setActive(name: String, active: Boolean): Boolean = withContext(Dispatchers.IO) {
        storage.ensureReady()
        val folder = folderOrNull(name) ?: return@withContext false
        val marker = File(folder, OFF_MARKER)
        if (active) {
            if (marker.exists() && !marker.delete()) throw IOException("Cannot switch on '$name'")
        } else {
            marker.writeText("")
        }
        changed()
        true
    }

    /** Deletes the skill with all its files. Returns false when the skill is unknown. */
    suspend fun remove(name: String): Boolean = withContext(Dispatchers.IO) {
        storage.ensureReady()
        val folder = folderOrNull(name) ?: return@withContext false
        if (!folder.deleteRecursively()) throw IOException("Could not delete every file of '$name'")
        changed()
        true
    }

    /** The folder of an existing skill, for running its scripts. */
    suspend fun folderOf(name: String): File? = withContext(Dispatchers.IO) {
        storage.ensureReady()
        folderOrNull(name)
    }

    /**
     * Writes the skills that ship with the app. On the first start all of them, later only when
     * [restore] is set, and then only those that are missing.
     */
    suspend fun seedBuiltIns(restore: Boolean = false) = withContext(Dispatchers.IO) {
        storage.ensureReady()
        storage.seedSkills(restore)
        changed()
    }

    private fun read(folder: File): Skill {
        val text = File(folder, SKILL_FILE).readText()
        val file = SkillFile.parse(text)
        return Skill(
            name = folder.name,
            description = file.scalar("description"),
            version = file.scalar("version").toIntOrNull() ?: 1,
            triggers = file.list("triggers"),
            text = text,
            active = !File(folder, OFF_MARKER).exists(),
            files = folder.walkTopDown().filter { it.isFile }.map { it.relativeTo(folder).path }
                .filter { it != SKILL_FILE && it != OFF_MARKER }.sorted().toList(),
        )
    }

    private fun folder(name: String): File {
        if (!NAME.matches(name)) {
            throw SkillException("A skill name is 1 to $MAX_NAME lowercase letters, digits or dashes, e.g. 'trip-planner'")
        }
        return File(root, name)
    }

    private fun folderOrNull(name: String): File? =
        if (NAME.matches(name)) File(root, name).takeIf { File(it, SKILL_FILE).isFile } else null

    private fun fileIn(folder: File, path: String): File {
        val target = File(folder, path).canonicalFile
        if (path.isBlank() || !target.path.startsWith(folder.canonicalPath + File.separator)) {
            throw SkillException("'$path' is not a path inside the skill")
        }
        return target
    }

    private fun write(file: File, text: String) {
        val parent = file.parentFile ?: throw IOException("No folder for ${file.path}")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create ${parent.path}")
        file.writeText(text)
    }

    private fun changed() = _changes.update { it + 1 }

    companion object {
        const val SKILL_FILE = "SKILL.md"
        const val MAX_NAME = 48
        private const val OFF_MARKER = ".disabled"
        private const val SEEDED_MARKER = ".seeded"
        private val NAME = Regex("[a-z0-9][a-z0-9-]{0,${MAX_NAME - 1}}")

        /** Turns any title into a usable skill name, or an empty string when nothing usable is left. */
        fun nameFrom(title: String): String =
            title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_NAME).trim('-')
    }
}
