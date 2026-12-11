package dev.arohi.agent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the code knows about one step. Only the code sets it; the model can only read it. */
enum class StepState(val label: String) {
    RUNNING("running"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),

    /** The step reported no error, but nothing checked that it did what was asked. */
    UNVERIFIED("unverified"),
}

enum class TaskState(val label: String) {
    OPEN("open"),
    PASSED("passed"),
    PROBLEMS("has_problems"),
    NOTHING_DONE("nothing_done"),
    ABANDONED("abandoned"),
}

class LedgerStep(val id: Int, val label: String, val taskId: Int?, val state: StepState, val detail: String)

class LedgerTask(val id: Int, val title: String, val state: TaskState)

/**
 * Adds the fields that say how far a tool result can be trusted: `ok`, `verified` and `state`.
 * A result counts as verified only when the tool checked its own work, or when it only read
 * something ([readOnly]), so the returned data is the proof.
 */
fun stampResult(result: JsonObject, readOnly: Boolean): JsonObject {
    val ok = result.boolean("ok") == true
    val verified = ok && (readOnly || result.boolean("verified") == true)
    val state = when {
        !ok -> StepState.FAILED
        verified -> StepState.SUCCEEDED
        else -> StepState.UNVERIFIED
    }
    return JsonObject(
        result + mapOf(
            "ok" to JsonPrimitive(ok),
            "verified" to JsonPrimitive(verified),
            "state" to JsonPrimitive(state.label),
        ),
    )
}

/**
 * The record of what really happened: every tool call is a step, and steps can be grouped into
 * a task. It lives in memory only, so it is empty after the app restarts.
 */
class TaskLedger {
    private val steps = ArrayList<LedgerStep>()
    private val tasks = ArrayList<LedgerTask>()
    private var nextId = 1
    private val _changes = MutableStateFlow(0)

    /** Increases whenever a task or a step changes. */
    val changes: StateFlow<Int> = _changes

    /** Opens a task; later steps belong to it. A task that was still open is marked abandoned. */
    @Synchronized
    fun startTask(title: String): LedgerTask {
        openTask()?.let { replaceTask(LedgerTask(it.id, it.title, TaskState.ABANDONED)) }
        val task = LedgerTask(nextId++, title, TaskState.OPEN)
        tasks += task
        if (tasks.size > MAX_TASKS) tasks.removeAt(0)
        _changes.update { it + 1 }
        return task
    }

    /** Records that a step started and returns its id. */
    @Synchronized
    fun begin(label: String): Int {
        val step = LedgerStep(nextId++, label, openTask()?.id, StepState.RUNNING, "")
        steps += step
        if (steps.size > MAX_STEPS) steps.removeAt(0)
        _changes.update { it + 1 }
        return step.id
    }

    /**
     * Records how a step ended. Returns the step that ran just before it in the same task when
     * that one did not pass, so the caller can put this fact next to the new result.
     */
    @Synchronized
    fun end(id: Int, state: StepState, detail: String): LedgerStep? {
        val index = steps.indexOfFirst { it.id == id }
        if (index < 0) return null
        val step = steps[index]
        steps[index] = LedgerStep(step.id, step.label, step.taskId, state, detail.take(MAX_DETAIL_CHARS))
        _changes.update { it + 1 }
        val taskId = step.taskId ?: return null
        return steps.subList(0, index)
            .lastOrNull { it.taskId == taskId && it.state != StepState.RUNNING }
            ?.takeIf { it.state != StepState.SUCCEEDED }
    }

    /** Finds exact non-empty evidence from an app-measured successful step. */
    @Synchronized
    fun verifiedEvidence(evidence: String): String? {
        val proof = evidence.trim()
        if (proof.isBlank()) return null
        return steps.lastOrNull { it.state != StepState.RUNNING }
            ?.takeIf { it.state == StepState.SUCCEEDED && it.detail == proof }?.detail
    }

    /**
     * How many times in a row the step [id] has now failed in the same way: the same label and
     * the same error, with no other outcome of that label in between. 0 when the step did not fail.
     */
    @Synchronized
    fun failedInARow(id: Int): Int {
        val step = steps.firstOrNull { it.id == id }?.takeIf { it.state == StepState.FAILED } ?: return 0
        return steps.filter { it.label == step.label && it.id <= id && it.state != StepState.RUNNING }
            .takeLastWhile { it.state == StepState.FAILED && it.detail == step.detail }
            .size
    }

    /** The open task, or the newest one when none is open. */
    @Synchronized
    fun currentTask(): LedgerTask? = openTask() ?: tasks.lastOrNull()

    /** Steps of one task, or with null the newest steps that belong to no task. */
    @Synchronized
    fun stepsOf(taskId: Int?): List<LedgerStep> {
        val own = steps.filter { it.taskId == taskId }
        return if (taskId == null) own.takeLast(MAX_LOOSE_STEPS) else own
    }

    /** Steps of a task that did not pass and were not made good by a later pass of the same step. */
    @Synchronized
    fun problemsOf(taskId: Int): List<LedgerStep> {
        val own = steps.filter { it.taskId == taskId }
        return own.filterIndexed { index, step ->
            (step.state == StepState.FAILED || step.state == StepState.UNVERIFIED) &&
                own.drop(index + 1).none { it.label == step.label && it.state == StepState.SUCCEEDED }
        }
    }

    /**
     * Closes the open task with the state the steps prove; the caller has no say in it.
     * The task stays open while a step is still running. Returns null when no task is open.
     */
    @Synchronized
    fun finishTask(): LedgerTask? {
        val task = openTask() ?: return null
        val own = steps.filter { it.taskId == task.id }
        val state = when {
            own.any { it.state == StepState.RUNNING } -> return task
            own.isEmpty() -> TaskState.NOTHING_DONE
            problemsOf(task.id).isEmpty() -> TaskState.PASSED
            else -> TaskState.PROBLEMS
        }
        return LedgerTask(task.id, task.title, state).also(::replaceTask)
    }

    private fun openTask(): LedgerTask? = tasks.lastOrNull()?.takeIf { it.state == TaskState.OPEN }

    private fun replaceTask(task: LedgerTask) {
        val index = tasks.indexOfFirst { it.id == task.id }
        if (index >= 0) tasks[index] = task
        _changes.update { it + 1 }
    }

    private companion object {
        const val MAX_STEPS = 200
        const val MAX_TASKS = 30
        const val MAX_LOOSE_STEPS = 10
        const val MAX_DETAIL_CHARS = 200
    }
}
