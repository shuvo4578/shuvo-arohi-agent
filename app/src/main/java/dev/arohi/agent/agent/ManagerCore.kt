package dev.arohi.agent.agent

import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.net.ApiException
import dev.arohi.agent.net.ChatReply
import dev.arohi.agent.net.ChatTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The parts of the app's chat the Manager writes to. Kept narrow so a turn can be tested without Android. */
interface ManagerChat {
    fun addUserText(text: String): Long
    fun addAgentText(text: String)
    fun addNote(text: String)
    fun history(maxChars: Int, beforeId: Long): List<Pair<Boolean, String>>
    suspend fun rewindTo(messageId: Long): Boolean
}

/** The text-only user-facing Manager. It shares the chat and permission-aware tools, never the voice socket. */
class ManagerCore(
    private val loadSettings: suspend () -> AppSettings,
    private val loadKey: suspend (String) -> String,
    private val loadInstructions: suspend () -> String,
    private val requestChat: suspend (String, String, String, List<JsonObject>, List<JsonObject>) -> ChatReply,
    private val chat: ManagerChat,
    private val tools: ToolRegistry,
    private val scope: CoroutineScope,
    private val runEvents: RunEventRecorder? = null,
) {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val lock = Any()
    private var generation = 0L
    private var request: Job? = null
    private val pendingEvents = ArrayDeque<String>()
    private val pendingPrompts = ArrayDeque<Pair<String, Long>>()
    private var eventTurnQueued = false

    /** Offers a typed user reply to the app's pending interrupted-worker consent question. */
    var onUserReply: (String) -> Boolean = { false }

    /** Persists every typed message immediately; a busy turn cannot silently drop it. */
    fun sendText(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        if (onUserReply(prompt)) {
            chat.addUserText(prompt)
            return
        }
        val id = chat.addUserText(prompt)
        val startNow = synchronized(lock) {
            pendingPrompts.addLast(prompt to id)
            !_busy.value
        }
        if (startNow) startNextTurn()
    }

    /** Cancels the active response and drops queued prompts that the rewind removed. */
    fun cancelForRewind(boundaryId: Long) {
        synchronized(lock) {
            generation++
            request?.cancel()
            request = null
            pendingPrompts.removeAll { it.second >= boundaryId }
            pendingEvents.clear()
            eventTurnQueued = false
            _busy.value = false
        }
    }

    private fun startNextTurn() {
        synchronized(lock) {
            if (_busy.value || pendingPrompts.isEmpty()) return
            val prompt = pendingPrompts.removeFirst()
            // Keep the lock until startTurn marks the turn busy, so another sender cannot steal a race.
            startTurn(prompt.first, prompt.second)
        }
    }

    /** Cancels the active turn, removes the chosen message and everything after it, then sends. */
    fun rewindAndSend(boundaryId: Long, text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        cancelForRewind(boundaryId)
        scope.launch {
            if (!chat.rewindTo(boundaryId)) {
                chat.addNote("পেছনে ফেরানো যায়নি: বার্তাটি এই কথোপকথনে নেই")
                return@launch
            }
            val id = chat.addUserText(prompt)
            // Prompts queued before the rewound point come first; the edited text follows them.
            synchronized(lock) { pendingPrompts.addLast(prompt to id) }
            startNextTurn()
        }
    }

    /**
     * Gives the Manager something the app itself measured, such as a worker that ended. It is never shown
     * as the user's own message; the Manager decides what to tell the user about it.
     */
    fun onAppEvent(text: String) {
        val event = text.trim()
        if (event.isEmpty()) return
        synchronized(lock) {
            pendingEvents.addLast(event)
            while (pendingEvents.size > MAX_PENDING_EVENTS) pendingEvents.removeFirst()
        }
        scheduleEventTurn()
    }

    /** Stops the running turn; its late answer is not added to the chat. Queued input is reported, not dropped silently. */
    fun stop() {
        val dropped = synchronized(lock) {
            generation++
            request?.cancel()
            request = null
            _busy.value = false
            pendingPrompts.size.also { pendingPrompts.clear() }
        }
        if (dropped > 0) chat.addNote("Manager বন্ধ করা হলো; অপেক্ষমাণ ${dropped}টি বার্তা বাতিল হয়েছে")
    }

    private fun scheduleEventTurn() {
        val shouldQueue = synchronized(lock) {
            if (_busy.value || pendingEvents.isEmpty() || eventTurnQueued) false
            else {
                eventTurnQueued = true
                true
            }
        }
        if (!shouldQueue) return
        scope.launch {
            kotlinx.coroutines.yield()
            synchronized(lock) {
                eventTurnQueued = false
                if (!_busy.value) {
                    if (pendingPrompts.isNotEmpty()) {
                        val next = pendingPrompts.removeFirst()
                        startTurn(next.first, next.second)
                    } else if (pendingEvents.isNotEmpty()) {
                        startTurn(null)
                    }
                }
            }
        }
    }

    private fun startTurn(prompt: String?, beforeId: Long = Long.MAX_VALUE) {
        synchronized(lock) {
            if (_busy.value) return
            _busy.value = true
            val ticket = ++generation
            val events = pendingEvents.toList().also { pendingEvents.clear() }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runTurn(prompt, events, beforeId, ticket)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isCurrent(ticket)) chat.addNote("Manager: ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    val next = synchronized(lock) {
                        if (generation != ticket) return@synchronized null
                        request = null
                        _busy.value = false
                        if (pendingPrompts.isEmpty()) null else pendingPrompts.removeFirst()
                    }
                    if (next != null) {
                        startTurn(next.first, next.second)
                    } else if (isCurrent(ticket)) {
                        scheduleEventTurn()
                    }
                }
            }
            request = job
            job.start()
        }
    }

    private suspend fun runTurn(prompt: String?, events: List<String>, beforeId: Long, ticket: Long) {
        val run = runEvents?.start(RunKind.MANAGER, prompt?.take(120) ?: "App event")
        try {
        val config = loadSettings()
        if (config.killSwitch) throw ApiException("Kill switch চালু আছে")
        val endpoint = config.worker
        if (endpoint.url.isBlank() || endpoint.model.isBlank()) {
            throw ApiException("AI Models-এ Manager-এর model address ও নাম দিন")
        }
        val key = loadKey(endpoint.keyName)
        val messages = chat.history(MAX_HISTORY_CHARS, beforeId).map { (isUser, text) ->
            turnJson(ChatTurn(if (isUser) "user" else "assistant", text))
        }.toMutableList()
        val instructions = loadInstructions().trim().ifEmpty { FALLBACK_INSTRUCTIONS }
        val measured = measuredStatus()
        messages.add(0, turnJson(ChatTurn("system", systemInstruction(instructions, events, measured))))
        if (prompt != null) {
            messages += turnJson(ChatTurn("user", prompt))
        } else {
            messages += turnJson(ChatTurn("user", EVENT_TURN_PROMPT))
        }
        val availableTools = tools.managerTools()
        val declarations = availableTools.map(::openAiTool)

        repeat(MAX_ROUNDS) {
            ensureCurrent(ticket)
            val reply = withModelRetry(run) {
                requestChat(endpoint.url, key, endpoint.model, messages, declarations)
            }
            ensureCurrent(ticket)
            if (reply.calls.isEmpty()) {
                val answer = reply.text?.trim().orEmpty()
                if (answer.isEmpty()) throw ApiException("Manager-এর model খালি উত্তর দিয়েছে")
                chat.addAgentText(answer)
                run?.finish(RunState.COMPLETED, "answered")
                return
            }
            messages += assistantCalls(reply)
            for (call in reply.calls) {
                ensureCurrent(ticket)
                val args = parseToolArguments(call.arguments)
                val result = when {
                    args == null -> tools.reject(run, call.name, "Tool-এর arguments বৈধ JSON নয়")
                    availableTools.none { it.name == call.name } -> tools.reject(run, call.name, "Manager cannot use this tool")
                    else -> tools.call(call.name, args, run = run)
                }
                ensureCurrent(ticket)
                messages += buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", call.id)
                    put("content", result.toString().take(MAX_RESULT_CHARS))
                }
            }
        }
        throw ApiException("Manager নির্ধারিত tool-call সীমায় পৌঁছেছে; কাজ অসম্পূর্ণ")
        } catch (e: CancellationException) {
            withContext(NonCancellable) { run?.finish(RunState.CANCELLED, "stopped before the turn finished") }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable) { run?.finish(RunState.FAILED, e.message ?: e.javaClass.simpleName) }
            throw e
        }
    }

    /** A short status built from stored run events, so progress answers cannot be invented. */
    private suspend fun measuredStatus(): String {
        val recorder = runEvents ?: return ""
        return recorder.recent(4).joinToString("\n") { (run, events) ->
            val projected = projectRun(run, events)
            "- ${run.kind.name.lowercase()} \"${run.title}\": ${run.state.name.lowercase()}; " +
                "checked=${projected.passed}, unverified=${projected.unverified}, failed=${projected.failed}"
        }
    }

    private fun systemInstruction(instructions: String, events: List<String>, measured: String): String {
        if (events.isEmpty() && measured.isBlank()) return instructions
        return buildString {
            append(instructions)
            if (events.isNotEmpty()) {
                append("\n\nThe app reported these measured facts since your last turn. They are not from the user:\n")
                events.forEach { append("- ").append(it).append('\n') }
            }
            if (measured.isNotBlank()) {
                append("\n\nCurrent measured run status (from the app, not the model; use it when the user asks about progress):\n")
                append(measured)
                append('\n')
            }
        }
    }

    private fun ensureCurrent(ticket: Long) {
        if (!isCurrent(ticket)) throw CancellationException("Manager turn was superseded")
    }

    private fun isCurrent(ticket: Long): Boolean = synchronized(lock) { generation == ticket }

    private fun turnJson(turn: ChatTurn) = buildJsonObject {
        put("role", turn.role)
        put("content", turn.text)
    }

    private fun assistantCalls(reply: ChatReply) = buildJsonObject {
        put("role", "assistant")
        put("content", reply.text ?: "")
        put("tool_calls", reply.rawCalls)
    }

    private fun parseToolArguments(raw: String): JsonObject? = try {
        Json.parseToJsonElement(raw.ifBlank { "{}" }) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

    private companion object {
        const val MAX_ROUNDS = 24
        const val MAX_HISTORY_CHARS = 24_000
        const val MAX_RESULT_CHARS = 8_000
        const val MAX_PENDING_EVENTS = 20
        const val EVENT_TURN_PROMPT =
            "Tell the user briefly, in their language, what these reported facts mean for their request. " +
                "Do not claim anything beyond the reported facts."
        val FALLBACK_INSTRUCTIONS = """
            You are Arohi Manager, the user's text-only primary agent. Reply to the user only through this chat.
            You can use the provided app tools and delegate suitable independent tasks to background workers.
            Workers report to you; never tell a worker to contact the user. Ask the user for missing information
            yourself. Use tools only within their descriptions and honor all permission prompts. Do not claim a
            task is complete until tool results or other evidence support that claim. Keep the user informed
            about work, questions, failures, and results. Never request or produce voice or audio.
        """.trimIndent()
    }
}
