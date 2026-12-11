package dev.arohi.agent.agent

import dev.arohi.agent.data.Memory
import dev.arohi.agent.data.MemoryStore
import dev.arohi.agent.data.SettingsStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

private const val OWNER = "memory"
private const val DEFAULT_RESULTS = 8
private const val MAX_RESULTS = 30
/** Tools that let the agent keep long-term memories and maintain its own instruction files. */
fun memoryTools(
    memory: MemoryStore,
    files: InstructionFiles,
    settings: SettingsStore,
): List<AgentTool> = listOf(
    AgentTool(
        name = "memory_add",
        description = "Save a lasting fact to long-term memory. One fact per call, written so it makes sense on its own.",
        parameters = schema(
            "text" to str("The fact to remember"),
            "tags" to strList("Short topic words, e.g. family, work, health"),
            required = listOf("text"),
        ),
        owner = OWNER,
    ) { args ->
        val text = args.need("text")
        val tags = args.strings("tags")
        val profileRequired = shouldSyncUserProfile(tags, text)
        val id = memory.add(text, tags)
        try {
            val profileUpdated = if (profileRequired) {
                files.updateUserProfile(listOf(text.trim()), settings.current().fileLimits)
                    .lineSequence()
                    .any { it.trim() == "- ${text.trim()}" }
            } else {
                false
            }
            val memoryVerified = memory.get(id)?.text == text.trim()
            checked(memoryVerified && (!profileRequired || profileUpdated), "read the memory and required user profile back") {
                put("id", id)
                put("user_profile_updated", profileUpdated)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (profileRequired) {
                throw ToolException("Memory $id was saved, but updating user.md failed: ${e.message}")
            }
            throw e
        }
    },
    AgentTool(
        name = "memory_search",
        description = "Find memories about a topic. Leave query empty to get the most recently changed memories. Optionally limit to one kind.",
        parameters = schema(
            "query" to str("What to look for"),
            "limit" to int("Most results to return, default $DEFAULT_RESULTS"),
            "full" to bool("Return complete memory records with metadata"),
            "kind" to str("Only this kind", enum = listOf("fact", "preference", "episode")),
        ),
        owner = OWNER,
        readOnly = true,
    ) { args ->
        val limit = (args.integer("limit") ?: DEFAULT_RESULTS).coerceIn(1, MAX_RESULTS)
        val query = args.string("query").orEmpty().trim()
        val kind = args.string("kind")?.takeIf { it.isNotBlank() }
        val found = if (query.isEmpty()) {
            memory.list().filter { kind == null || it.kind == kind }.take(limit)
        } else {
            memory.search(query, limit, full = args.boolean("full") ?: false, kind = kind)
        }
        ok { putJsonArray("memories") { found.forEach { addJsonObject { describe(it, full = args.boolean("full") ?: false) } } } }
    },
    AgentTool(
        name = "memory_update",
        description = "Correct or extend an existing memory. Give the id from memory_search and the new text, the new tags or both.",
        parameters = schema(
            "id" to int("Id of the memory"),
            "text" to str("New text; leave out to keep the text"),
            "tags" to strList("New tags; leave out to keep the tags"),
            required = listOf("id"),
        ),
        owner = OWNER,
    ) { args ->
        val id = args.memoryId()
        val text = args.string("text")?.takeIf { it.isNotBlank() }
        val tags = if ("tags" in args) args.strings("tags") else null
        if (text == null && tags == null) throw ToolException("Give new text, new tags or both")
        if (!memory.update(id, text, tags)) throw ToolException("No memory has id $id")
        val stored = memory.get(id)
        checked(stored != null && (text == null || stored.text == text.trim()), "read the memory back from the database")
    },
    AgentTool(
        name = "memory_delete",
        description = "Delete a memory that is wrong or no longer true.",
        parameters = schema("id" to int("Id of the memory"), required = listOf("id")),
        owner = OWNER,
    ) { args ->
        val id = args.memoryId()
        memory.get(id) ?: throw ToolException("No memory has id $id")
        if (!memory.delete(id)) throw ToolException("No memory has id $id")
        checked(memory.get(id) == null, "looked for the memory in the database after deleting it")
    },
    AgentTool(
        name = "instruction_read",
        description = "Read one of your instruction files in full, with its size and size limit.",
        parameters = schema("file" to fileArgument(), required = listOf("file")),
        owner = OWNER,
        readOnly = true,
    ) { args ->
        val file = args.instructionFile()
        val text = files.read(file)
        val limit = file.limit(settings.current().fileLimits)
        ok {
            put("text", text)
            put("size", text.length)
            put("limit", limit)
        }
    },
    AgentTool(
        name = "instruction_write",
        description = "Create or replace one of the app's editable instruction files. Use for soul, user profile, system, memory, manager, coding-worker or research-worker guidance. Keep each file's role, preserve unrelated rules, stay within its configured size limit and read it back after writing. In ordinary cases do not ask for permission; follow the user's request and explain important changes in the conversation. Changes apply on the next connection.",
        parameters = schema(
            "file" to fileArgument(),
            "text" to str("The complete new content of the file, in markdown"),
            required = listOf("file", "text"),
        ),
        owner = OWNER,
    ) { args ->
        val file = args.instructionFile()
        val text = args.need("text")
        val limits = settings.current().fileLimits
        val limit = file.limit(limits)
        if (text.length > limit) throw ToolException("Text is ${text.length} characters but the limit is $limit")
        try {
            files.write(file, text, limits)
        } catch (e: FileTooLargeException) {
            throw ToolException(e.message.orEmpty())
        } catch (e: IOException) {
            throw ToolException("Could not save ${file.fileName}: ${e.message}")
        }
        checked(files.read(file) == text, "read ${file.fileName} back from storage") { put("size", text.length) }
    },
    AgentTool(
        name = "instruction_set_limit",
        description = "Change the size limit of an instruction file. Smaller limits keep your context small.",
        parameters = schema(
            "file" to fileArgument(),
            "chars" to int(
                "New limit in characters, ${InstructionFile.LIMIT_RANGE.first} to ${InstructionFile.LIMIT_RANGE.last}",
            ),
            required = listOf("file", "chars"),
        ),
        owner = OWNER,
    ) { args ->
        val file = args.instructionFile()
        val chars = args.integer("chars") ?: throw ToolException("Missing argument 'chars'")
        if (chars !in InstructionFile.LIMIT_RANGE) {
            throw ToolException(
                "The limit must be between ${InstructionFile.LIMIT_RANGE.first} and ${InstructionFile.LIMIT_RANGE.last}",
            )
        }
        settings.update { it.copy(fileLimits = file.withLimit(it.fileLimits, chars)) }
        checked(file.limit(settings.current().fileLimits) == chars, "read the limit back from the settings") {
            put("limit", chars)
        }
    },
)

internal fun shouldSyncUserProfile(tags: List<String>, text: String): Boolean =
    isDirectUserProfileFact(tags, text)

private fun fileArgument() = str("Which file", enum = InstructionFile.entries.map { it.fileName })

private fun JsonObject.instructionFile(): InstructionFile {
    val name = need("file")
    return InstructionFile.byName(name) ?: throw ToolException("Unknown file '$name'")
}

private fun JsonObject.memoryId(): Long =
    (this["id"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong() ?: throw ToolException("Missing argument 'id'")

private fun JsonObjectBuilder.describe(memory: Memory, full: Boolean = false) {
    put("id", memory.id)
    put("text", memory.text)
    put("tags", memory.tags.joinToString(", "))
    put("updated", Instant.ofEpochMilli(memory.updated).atZone(ZoneId.systemDefault()).toLocalDate().toString())
    if (full) {
        put("kind", memory.kind)
        put("source", memory.source)
        put("trust", memory.trust)
        put("importance", memory.importance)
        put("pinned", memory.pinned)
        memory.supersededBy?.let { put("superseded_by", it) }
        memory.validFrom?.let { put("valid_from", it) }
        memory.validTo?.let { put("valid_to", it) }
        memory.lastUsedAt?.let { put("last_used_at", it) }
    }
}
