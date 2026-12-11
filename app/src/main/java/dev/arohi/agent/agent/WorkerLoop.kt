package dev.arohi.agent.agent

import dev.arohi.agent.data.StepCounts
import dev.arohi.agent.data.WorkerCheckpoint
import dev.arohi.agent.net.ChatReply
import dev.arohi.agent.net.ToolCall
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** How a worker's conversation ended. [finished] is true only when its model gave a final answer. */
class WorkerEnd(val finished: Boolean, val text: String)

/** A tool in the form an OpenAI-compatible endpoint expects. */
fun openAiTool(tool: AgentTool): JsonObject = buildJsonObject {
    put("type", "function")
    putJsonObject("function") {
        put("name", tool.name)
        put("description", tool.description)
        put("parameters", openAiSchema(tool.parameters ?: schema()))
    }
}

/** The app's schemas name types the Gemini way ("OBJECT"); OpenAI-compatible endpoints want them in lower case. */
fun openAiSchema(schema: JsonObject): JsonObject = JsonObject(
    schema.mapValues { (key, value) ->
        when {
            key == "type" && value is JsonPrimitive -> JsonPrimitive(value.content.lowercase())
            value is JsonObject -> openAiSchema(value)
            else -> value
        }
    },
)

fun chatMessage(role: String, text: String): JsonObject = buildJsonObject {
    put("role", role)
    put("content", text)
}

/**
 * One worker's conversation with its model: ask, run the tools it calls, give the measured
 * results back, until it answers without a tool call. The worker's steps are counted here by
 * the state the app measured, so what a worker did never rests on the worker's own words.
 *
 * After every completed tool result the exact conversation is saved. If the app stops, the next
 * run continues from that saved point. A tool call that was running when the app stopped is never
 * retried automatically: its result is marked unverified and the model is told to check first.
 */
class WorkerLoop(
    private val tools: ToolRegistry,
    /** Names of the tools this worker may call. */
    private val allowed: Set<String>,
    /** Sends the conversation so far to the worker's model. */
    private val ask: suspend (List<JsonObject>) -> ChatReply,
    /** Told after every tool step: what ran, how it ended, and the counts so far. */
    private val onStep: suspend (String, StepCounts) -> Unit = { _, _ -> },
    /** Saves the exact conversation after every completed tool result. */
    private val onCheckpoint: suspend (WorkerCheckpoint) -> Unit = {},
    /** Shared event writer for this worker run. */
    private val run: RunHandle? = null,
    /** Stores a lesson only after the app measured a successful recovery. */
    private val verifiedLessonSink: suspend (String, String, String, String) -> Unit = { _, _, _, _ -> },
) {
    /** The steps so far. Also right when [run] ends with an exception. */
    var counts = StepCounts()
        private set

    /**
     * Runs the task, or continues it from [checkpoint].
     * A checkpoint with no messages means the worker was created but has not started yet.
     */
    suspend fun run(
        task: String,
        kindRules: String = "",
        checkpoint: WorkerCheckpoint? = null,
    ): WorkerEnd {
        val workspaceRules = """
            Workspace access rule: access only files relevant to the user's explicit task; that task authorizes necessary reads and the specific requested changes. Do not inspect unrelated files. If the target or change is unclear, stop and report that clarification is needed. Apply this to file, skill/plugin, and sandbox tools.
        """.trimIndent()
        val system = buildString {
            append(WORKER_FACTS)
            append("\n\n")
            append(workspaceRules)
            if (kindRules.isNotBlank()) append("\n\n").append(kindRules.trim())
        }
        val resumed = checkpoint?.takeUnless { it.messages.isEmpty() }
        val messages: MutableList<JsonObject>
        var doneRounds: Int
        var lastFailure: String
        var sameFailures: Int
        if (resumed == null) {
            messages = arrayListOf(chatMessage("system", system), chatMessage("user", task))
            doneRounds = 0
            lastFailure = ""
            sameFailures = 0
            counts = StepCounts()
            save(messages, doneRounds, lastFailure, sameFailures, -1)
        } else {
            val restored = resumed.messages.mapNotNull { it as? JsonObject }
            if (restored.size != resumed.messages.size) {
                return WorkerEnd(false, "The saved worker checkpoint is invalid; no tool was retried")
            }
            messages = restored.toMutableList()
            doneRounds = resumed.doneRounds.coerceIn(0, MAX_ROUNDS)
            lastFailure = resumed.lastFailure
            sameFailures = resumed.sameFailures
            counts = resumed.counts
            if (messages.size < 2 || messages.first().string("role") != "system" || messages[1].string("role") != "user") {
                return WorkerEnd(false, "The saved worker checkpoint is invalid; no tool was retried")
            }
            if (repairMissingResults(messages, resumed.inFlight)) doneRounds = (doneRounds + 1).coerceAtMost(MAX_ROUNDS)
            save(messages, doneRounds, lastFailure, sameFailures, -1)
        }

        var recoveryFailure = ""
        repeat((MAX_ROUNDS - doneRounds).coerceAtLeast(0)) {
            val reply = ask(messages)
            if (reply.calls.isEmpty()) {
                val text = reply.text?.trim().orEmpty()
                return if (text.isEmpty()) WorkerEnd(false, "The worker's model ended with an empty answer") else WorkerEnd(true, text)
            }
            messages += buildJsonObject {
                put("role", "assistant")
                put("content", reply.text?.let(::JsonPrimitive) ?: JsonNull)
                put("tool_calls", reply.rawCalls)
            }
            save(messages, doneRounds, lastFailure, sameFailures, -1)
            reply.calls.forEachIndexed { index, call ->
                save(messages, doneRounds, lastFailure, sameFailures, index)
                val result = runCall(call)
                val state = result.string("state")
                counts = when (state) {
                    StepState.SUCCEEDED.label -> counts.copy(passed = counts.passed + 1)
                    StepState.UNVERIFIED.label -> counts.copy(unverified = counts.unverified + 1)
                    else -> counts.copy(failed = counts.failed + 1)
                }
                if (state == StepState.SUCCEEDED.label && recoveryFailure.isNotBlank()) {
                    verifiedLessonSink("${call.name} task", recoveryFailure.take(300), "Verified successful retry of ${call.name}", "ToolRegistry measured state=succeeded for ${call.name}")
                    recoveryFailure = ""
                }
                onStep("${call.name}: $state", counts)
                messages += toolMessage(call.id, result)
                val failure = if (state == StepState.FAILED.label) "${call.name} ${call.arguments} ${result.string("error")}" else ""
                if (failure.isNotEmpty()) recoveryFailure = result.string("error").orEmpty().ifBlank { failure }
                sameFailures = if (failure.isNotEmpty() && failure == lastFailure) sameFailures + 1 else 1
                lastFailure = failure
                if (index == reply.calls.lastIndex) doneRounds = (doneRounds + 1).coerceAtMost(MAX_ROUNDS)
                save(messages, doneRounds, lastFailure, sameFailures, -1)
                if (failure.isNotEmpty() && sameFailures >= MAX_SAME_FAILURES) {
                    verifiedLessonSink("${call.name} task", failure.take(300), "No verified fix found after $sameFailures identical failures", "WorkerLoop counted $sameFailures consecutive app-measured failures with the same error")
                    return WorkerEnd(
                        false,
                        "Stopped: the step ${call.name} failed $sameFailures times in a row with the same error: ${result.string("error")}",
                    )
                }
            }
        }
        return WorkerEnd(false, "Stopped after $MAX_ROUNDS rounds without a final answer")
    }

    /** The message the model gets for a call that was already running when the app stopped. */
    private fun interruptedResult(running: Boolean): JsonObject = buildJsonObject {
        put("ok", false)
        put("verified", false)
        put("state", if (running) StepState.UNVERIFIED.label else StepState.FAILED.label)
        put(
            "error",
            if (running) {
                "The app stopped before this call's result was saved, so whether it ran is unknown. Check the real state before retrying; do not assume it succeeded or failed."
            } else {
                "The app stopped before this call ran, so it did not run."
            },
        )
    }

    /**
     * Completes an assistant turn that has calls without tool results. Returns true when a turn
     * was completed, so its round counts as processed. No tool is run here.
     */
    private fun repairMissingResults(messages: MutableList<JsonObject>, inFlight: Int): Boolean {
        val assistantIndex = messages.indexOfLast { message ->
            message.string("role") == "assistant" && message["tool_calls"] is JsonArray
        }
        if (assistantIndex < 0) return false
        val calls = (messages[assistantIndex]["tool_calls"] as JsonArray).mapNotNull(::parseCall)
        if (calls.isEmpty()) return false
        val answered = messages.drop(assistantIndex + 1)
            .filter { it.string("role") == "tool" }
            .mapNotNull { it.string("tool_call_id") }
            .toSet()
        val missing = calls.withIndex().filter { (_, call) -> call.id !in answered }
        if (missing.isEmpty()) return false
        for ((index, call) in missing) {
            val running = index == inFlight
            if (running) counts = counts.copy(unverified = counts.unverified + 1)
            messages += toolMessage(call.id, interruptedResult(running))
        }
        return true
    }

    private suspend fun save(
        messages: List<JsonObject>,
        doneRounds: Int,
        lastFailure: String,
        sameFailures: Int,
        inFlight: Int,
    ) {
        onCheckpoint(
            WorkerCheckpoint(
                messages = JsonArray(messages),
                doneRounds = doneRounds,
                inFlight = inFlight,
                lastFailure = lastFailure,
                sameFailures = sameFailures,
                counts = counts,
            ),
        )
    }

    private fun parseCall(element: JsonElement): ToolCall? {
        val call = element as? JsonObject ?: return null
        val function = call["function"] as? JsonObject ?: return null
        val id = (call["id"] as? JsonPrimitive)?.content ?: return null
        val name = (function["name"] as? JsonPrimitive)?.content ?: return null
        return ToolCall(id, name, (function["arguments"] as? JsonPrimitive)?.content.orEmpty())
    }

    private fun toolMessage(id: String, result: JsonObject): JsonObject = buildJsonObject {
        put("role", "tool")
        put("tool_call_id", id)
        put("content", result.toString().take(MAX_RESULT_CHARS))
    }

    private suspend fun runCall(call: ToolCall): JsonObject {
        if (call.name !in allowed) return refused(call.name, "This worker may not use the tool '${call.name}'")
        val args = try {
            Json.parseToJsonElement(call.arguments.ifBlank { "{}" }) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return refused(call.name, "The arguments of '${call.name}' are not a JSON object")
        // Not written to the ledger: that holds the steps of the voice agent's own task.
        return tools.call(call.name, args, record = false, run = run)
    }

    private suspend fun refused(tool: String, reason: String): JsonObject {
        run?.refusedStep(tool, reason)
        return stampResult(
            buildJsonObject {
                put("ok", false)
                put("error", reason)
            },
            readOnly = false,
        )
    }

    private companion object {
        const val MAX_ROUNDS = 30
        const val MAX_SAME_FAILURES = 3
        const val MAX_RESULT_CHARS = 8_000

        /** Facts the worker's model needs about its situation. They say what is true, not which words to use. */
        val WORKER_FACTS = """
            You are a background worker inside the Arohi app on an Android phone. You were given one task. Nobody can
            answer questions while you work; you have only your tools. Your last message, the one without a tool call,
            is your report and is read by the main agent, not by the user.
            The app measures every tool call and writes the outcome into the result:
            - state "succeeded": the app checked and it is really done. "evidence" says what it checked.
            - state "unverified": no error came back, but nothing proved it had the wanted effect.
            - state "failed": it did not happen. "error" says why. The same step failing 3 times with the same error ends your run.
            The app also counts these states itself and shows the counts next to your report, so the report can only
            be believed where it matches them. Work that has no "succeeded" result is not known to be done.
            Use web_search and web_read to search the live web, read library docs, and debug errors via Tavily with auto key rotation. Use web_map to discover site URLs, web_crawl to bulk-read site content, and web_research + web_research_status for cited multi-source reports.
        """.trimIndent()
    }
}
