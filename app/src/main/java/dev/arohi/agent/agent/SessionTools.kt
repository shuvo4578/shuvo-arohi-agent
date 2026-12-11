package dev.arohi.agent.agent

import dev.arohi.agent.chat.ChatLog
import dev.arohi.agent.chat.ChatMessage
import dev.arohi.agent.data.SessionInfo
import dev.arohi.agent.data.SessionStore

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val OWNER = "sessions"
private const val DEFAULT_LIST = 20
private const val MAX_LIST = 50

/** How much message text one session_read call returns. */
private const val MAX_READ_CHARS = 8_000

private val ACTIONS = listOf("rename", "delete")
private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** Tools that let the agent find, read, rename and delete saved chat sessions. */
fun sessionTools(
    sessions: SessionStore,
    chat: ChatLog,
): List<AgentTool> = listOf(
    AgentTool(
        name = "session_list",
        description = "Find saved chat sessions by exact ID, or search their titles and messages. " +
            "Returns IDs, titles, times and message counts. The exact ID match is first.",
        parameters = schema(
            "query" to str("A full session ID or words to look for. Leave out to list the newest sessions"),
            "limit" to int("How many to return: default $DEFAULT_LIST, at most $MAX_LIST"),
        ),
        owner = OWNER,
        readOnly = true,
    ) { args ->
        val limit = (args.integer("limit") ?: DEFAULT_LIST).coerceIn(1, MAX_LIST)
        val query = args.string("query")?.trim().orEmpty()
        val found = if (query.isEmpty()) sessions.list().take(limit) else sessions.search(query, limit)
        val current = chat.sessionId.value
        ok { putJsonArray("sessions") { found.forEach { session -> addJsonObject { describe(session, current) } } } }
    },
    AgentTool(
        name = "session_read",
        description = "Read the messages of one saved session by its ID. With a query, only the messages that contain it. " +
            "A long session comes in parts: call again with 'from' set to the returned next_from.",
        parameters = schema(
            "id" to str("ID of the session"),
            "query" to str("Only return messages that contain these words"),
            "from" to int("Index of the first message to return, default 0"),
            required = listOf("id"),
        ),
        owner = OWNER,
        readOnly = true,
    ) { args ->
        val id = args.need("id")
        val session = sessions.get(id) ?: throw ToolException("No session has the ID '$id'. Call session_list to see the IDs")
        val query = args.string("query")?.trim().orEmpty()
        val from = (args.integer("from") ?: 0).coerceAtLeast(0)
        val matching = sessions.messages(id).withIndex()
            .filter { it.index >= from && (query.isEmpty() || it.value.text.contains(query, ignoreCase = true)) }
        val shown = fitting(matching)
        ok {
            describe(session, chat.sessionId.value)
            putJsonArray("found") {
                shown.forEach { (index, message) ->
                    addJsonObject {
                        put("index", index)
                        put("from", message.role.name.lowercase())
                        put("time", time(message.timeMillis))
                        put("text", message.text.take(MAX_READ_CHARS))
                    }
                }
            }
            if (shown.size < matching.size) put("next_from", matching[shown.size].index)
        }
    },
    AgentTool(
        name = "session_manage",
        description = "Rename a saved session or delete it for good with all its messages. " +
            "The session of the conversation going on now cannot be deleted here.",
        parameters = schema(
            "id" to str("ID of the session"),
            "action" to str("What to do", enum = ACTIONS),
            "title" to str("The new title, for rename"),
            required = listOf("id", "action"),
        ),
        owner = OWNER,
    ) { args ->
        val id = args.need("id")
        val action = args.need("action")
        val title = args.string("title").orEmpty().trim().take(MAX_TITLE_CHARS)
        when (action) {
            "rename" -> sessions.rename(id, title.ifEmpty { throw ToolException("Missing argument 'title'") })
            "delete" -> {
                if (id == chat.sessionId.value) {
                    throw ToolException("This is the session in use now. The user can delete it in the Sessions screen")
                }
                chat.delete(id)
            }
            else -> throw ToolException("Unknown action '$action'. Use one of: ${ACTIONS.joinToString()}")
        }
        val now = sessions.get(id)
        checked(if (action == "rename") now?.title == title else now == null, "read the session back from the database")
    },
)

/** The longest title a session can be given. */
const val MAX_TITLE_CHARS = 80

private fun JsonObjectBuilder.describe(session: SessionInfo, current: String) {
    put("id", session.id)
    put("title", session.title)
    put("last_used", time(session.updated))
    put("messages", session.messageCount)
    if (session.id == current) put("in_use_now", true)
}

/** The first messages that fit in [MAX_READ_CHARS]; always at least one, so reading can move on. */
private fun fitting(messages: List<IndexedValue<ChatMessage>>): List<IndexedValue<ChatMessage>> {
    var used = 0
    return messages.takeWhile { entry ->
        val fits = used == 0 || used + entry.value.text.length <= MAX_READ_CHARS
        used += entry.value.text.length.coerceAtLeast(1)
        fits
    }
}

private fun time(millis: Long): String = TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
