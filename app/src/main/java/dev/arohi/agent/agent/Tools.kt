package dev.arohi.agent.agent

import dev.arohi.agent.live.ToolDeclaration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A tool failed in a way the model should be told about in plain words. */
class ToolException(message: String) : Exception(message)

/** One capability the agent can call. */
class AgentTool(
    val name: String,
    val description: String,
    /** Argument schema, or null when the tool takes no arguments. */
    val parameters: JsonObject? = null,
    /** Group shown in the app, e.g. the skill or plugin that owns the tool. */
    val owner: String = "core",
    /** True when the tool only reads: what it returns is then its own proof. */
    val readOnly: Boolean = false,
    /** False for tools that are about the ledger itself and must not show up in it as steps. */
    val recorded: Boolean = true,
    /** False when only a background worker, never the voice agent, may invoke this capability. */
    val voiceAllowed: Boolean = true,
    /** Arguments whose values are added to the step name in the ledger, e.g. the plugin and its tool. */
    val labelKeys: List<String> = emptyList(),
    val run: suspend (JsonObject) -> JsonObject,
) {
    fun declaration() = ToolDeclaration(name, description, parameters)
}

/** Builds an OBJECT schema: `schema("query" to str("What to find"), required = listOf("query"))`. */
fun schema(vararg properties: Pair<String, JsonObject>, required: List<String> = emptyList()): JsonObject =
    buildJsonObject {
        put("type", "OBJECT")
        putJsonObject("properties") { properties.forEach { (name, type) -> put(name, type) } }
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
    }

fun str(description: String, enum: List<String> = emptyList()): JsonObject = buildJsonObject {
    put("type", "STRING")
    put("description", description)
    if (enum.isNotEmpty()) putJsonArray("enum") { enum.forEach { add(JsonPrimitive(it)) } }
}

fun int(description: String): JsonObject = buildJsonObject {
    put("type", "INTEGER")
    put("description", description)
}

fun bool(description: String): JsonObject = buildJsonObject {
    put("type", "BOOLEAN")
    put("description", description)
}

/** A list of strings. */
fun strList(description: String): JsonObject = buildJsonObject {
    put("type", "ARRAY")
    put("description", description)
    putJsonObject("items") { put("type", "STRING") }
}

/**
 * A successful result for a tool that changed something and then read the change back.
 * [proof] says what was read. When [seen] is false the tool fails instead of claiming success.
 */
fun checked(seen: Boolean, proof: String, build: JsonObjectBuilder.() -> Unit = {}): JsonObject {
    if (!seen) throw ToolException("No error was raised, but the change is not there. Checked: $proof")
    return ok {
        put("verified", true)
        put("evidence", proof)
        build()
    }
}

/** Shorthand for a successful tool result. */
fun ok(build: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("ok", true)
    build()
}

fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Required string argument. */
fun JsonObject.need(key: String): String =
    string(key)?.takeIf { it.isNotBlank() } ?: throw ToolException("Missing argument '$key'")

fun JsonObject.integer(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()

fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()

/** How one tool call ended. Each call makes a new object, so two equal ends in a row are both seen. */
class ToolEnd(val state: StepState)

/** Tools intentionally exposed to the text Manager despite being unavailable to voice mode. */
private val PRIMARY_EDIT_OWNERS = setOf("memory", "skills", "plugins")
private val MANAGER_EXTRA_TOOLS = setOf("instruction_write")
private val MANAGER_EXTRA_OWNERS = setOf(WORKER_TOOLS_OWNER, RECOVERY_TOOLS_OWNER)

/**
 * Whether the text Manager may both see and call this tool. The tool list and the call gate use
 * the same rule, so the Manager is never offered a tool that the registry would then refuse.
 */
private fun AgentTool.callableByManager(): Boolean =
    voiceAllowed || name in MANAGER_EXTRA_TOOLS || owner in PRIMARY_EDIT_OWNERS || owner in MANAGER_EXTRA_OWNERS

/** All tools the agent can use right now. Skills and plugins add and remove theirs at runtime. */
class ToolRegistry(private val ledger: TaskLedger? = null) {
    private val tools = LinkedHashMap<String, AgentTool>()

    /** Returns the reason when no tool may run right now (kill switch), or null when tools may run. */
    var blocked: suspend () -> String? = { null }

    private val _running = MutableStateFlow<List<String>>(emptyList())

    /** Labels of the agent's own tool calls that have not ended yet, oldest first. Worker calls are not in it. */
    val running: StateFlow<List<String>> = _running

    private val _lastEnd = MutableStateFlow<ToolEnd?>(null)

    /** How the agent's newest changing tool call ended, or its newest failed call. */
    val lastEnd: StateFlow<ToolEnd?> = _lastEnd

    @Synchronized
    fun register(tool: AgentTool) {
        tools[tool.name] = tool
    }

    @Synchronized
    fun registerAll(list: List<AgentTool>) = list.forEach { tools[it.name] = it }

    @Synchronized
    fun removeOwner(owner: String) {
        tools.values.removeAll { it.owner == owner }
    }

    @Synchronized
    fun all(): List<AgentTool> = tools.values.toList()

    @Synchronized
    fun voiceTools(): List<AgentTool> = tools.values.filter { it.voiceAllowed }

    /** Tools exposed to the text Manager: every user-facing capability except the voice task ledger. */
    @Synchronized
    fun managerTools(): List<AgentTool> = tools.values.filter {
        it.owner != TASK_TOOLS_OWNER && it.callableByManager()
    }

    /** Tools explicitly exposed to a worker. */
    @Synchronized
    fun workerTools(): List<AgentTool> = tools.values.filter {
        it.owner != WORKER_TOOLS_OWNER && it.owner != RECOVERY_TOOLS_OWNER && it.owner != TASK_TOOLS_OWNER
    }

    @Synchronized
    fun find(name: String): AgentTool? = tools[name]

    /**
     * Runs the tool and always returns a result object; failures become `{ok:false,error}`.
     * The code, not the tool's caller, adds `verified` and `state`, and writes the step to the ledger.
     * With [record] false the step stays out of the ledger; background workers count their own steps.
     */
    suspend fun call(name: String, args: JsonObject, record: Boolean = true, run: RunHandle? = null): JsonObject {
        val tool = find(name) ?: return refuse(run, name, failure("Unknown tool '$name'"))
        if (!record && (tool.owner == WORKER_TOOLS_OWNER || tool.owner == RECOVERY_TOOLS_OWNER)) {
            return refuse(run, name, failure("A worker cannot start, inspect, or stop other workers, or record recovery decisions"))
        }
        if (record && !tool.callableByManager()) {
            return refuse(run, name, failure("This tool is available only to background workers"))
        }
        if (!record && tool.owner == TASK_TOOLS_OWNER) {
            return refuse(run, name, failure("The in-memory primary-agent task ledger is not available to workers"))
        }
        if (!tool.recorded || !record) return measured(tool, args, record, run)
        val label = stepLabel(tool, args)
        _running.update { it + label }
        try {
            val result = measured(tool, args, record, run)
            val state = StepState.entries.first { it.label == result.string("state") }
            if (!tool.readOnly || state == StepState.FAILED) _lastEnd.value = ToolEnd(state)
            return result
        } finally {
            _running.update { it - label }
        }
    }

    suspend fun reject(run: RunHandle?, name: String, reason: String): JsonObject {
        val stamped = stampResult(failure(reason), readOnly = false)
        run?.refusedStep(name, reason)
        return stamped
    }

    private suspend fun refuse(run: RunHandle?, name: String, result: JsonObject): JsonObject =
        reject(run, name, result.string("error") ?: "Tool was refused")

    private suspend fun measured(tool: AgentTool, args: JsonObject, record: Boolean, run: RunHandle?): JsonObject {
        val label = stepLabel(tool, args)
        val eventStepId = if (tool.recorded) run?.startStep(tool.name, label) else null
        val stepId = if (tool.recorded && record) ledger?.begin(label) else null
        val result = try {
            stampResult(blocked()?.let(::failure) ?: attempt(tool, args), tool.readOnly)
        } catch (e: CancellationException) {
            stepId?.let { ledger?.end(it, StepState.UNVERIFIED, "stopped before it finished; side effect unknown") }
            run?.endStep(eventStepId, tool.name, StepState.UNVERIFIED, "stopped before it finished; side effect unknown", null)
            throw e
        }
        val state = StepState.entries.first { it.label == result.string("state") }
        val payload = measuredPayload(result)
        run?.endStep(eventStepId, tool.name, state, result.string("error") ?: result.string("evidence"), payload)
        if (stepId == null) {
            noteFileChange(run, eventStepId, state, tool.name, result)
            return result
        }
        val detail = result.string("error") ?: result.string("evidence").orEmpty()
        val before = ledger?.end(stepId, state, detail)
        noteFileChange(run, eventStepId, state, tool.name, result)
        val failures = ledger?.failedInARow(stepId) ?: 0
        if (before == null && failures < 2) return result
        return buildJsonObject {
            result.forEach { (key, value) -> put(key, value) }
            if (failures >= 2) put("same_error_count", failures)
            if (before != null) {
                putJsonObject("previous_step") {
                    put("name", before.label)
                    put("state", before.state.label)
                    put("detail", before.detail)
                }
            }
        }
    }

    private suspend fun noteFileChange(
        run: RunHandle?,
        stepId: Long?,
        state: StepState,
        toolName: String,
        result: JsonObject,
    ) {
        if (state == StepState.SUCCEEDED && result.string("diff") != null) {
            run?.fileChanged(stepId, toolName, result)
        }
    }

    private suspend fun attempt(tool: AgentTool, args: JsonObject): JsonObject = try {
        tool.run(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ToolException) {
        failure(e.message ?: "Tool failed")
    } catch (e: Exception) {
        // A tool must never take the voice session down; the model is told what went wrong.
        failure("${e.javaClass.simpleName}: ${e.message}")
    }

    private fun stepLabel(tool: AgentTool, args: JsonObject): String =
        (listOf(tool.name) + tool.labelKeys.mapNotNull { args.string(it) }).joinToString(" ")

    private fun failure(message: String) = buildJsonObject {
        put("ok", false)
        put("error", message)
    }
}
