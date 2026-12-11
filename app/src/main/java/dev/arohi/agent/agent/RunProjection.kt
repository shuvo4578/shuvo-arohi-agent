package dev.arohi.agent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** One tool step as the UI shows it, built only from stored measured events. */
data class ProjectedStep(
    val id: Long?,
    val tool: String,
    val label: String,
    val state: StepState,
    val detail: String?,
    val output: String?,
)

/** A run with its steps in event order. The UI never makes up a step that has no event. */
data class ProjectedDiff(
    val path: String,
    val text: String,
    val added: Int,
    val removed: Int,
    val truncated: Boolean,
)

data class ProjectedRun(
    val id: String,
    val kind: RunKind,
    val title: String,
    val state: RunState,
    val created: Long,
    val updated: Long,
    val steps: List<ProjectedStep>,
    val diffs: List<ProjectedDiff>,
    val detail: String?,
) {
    val passed: Int get() = steps.count { it.state == StepState.SUCCEEDED }
    val unverified: Int get() = steps.count { it.state == StepState.UNVERIFIED }
    val failed: Int get() = steps.count { it.state == StepState.FAILED }

    /** The first measured tool label, never the user's prompt, so a card title cannot be invented. */
    val firstStepLabel: String? get() = steps.firstOrNull()?.label?.trim()?.takeIf { it.isNotEmpty() }

    val latestStep: ProjectedStep? get() = steps.lastOrNull()
}

/** Turns stored events into the timeline projection. A step exists only when an event opened it. */
fun projectRun(run: RunRecord, events: List<RunEvent>): ProjectedRun {
    val steps = ArrayList<ProjectedStep>()
    val index = HashMap<Long, Int>()
    var detail: String? = null
    val diffs = ArrayList<ProjectedDiff>()
    events.sortedBy { it.seq }.forEach { event ->
        when (event.type) {
            RunEventType.STEP_STARTED -> {
                val step = ProjectedStep(
                    id = event.stepId,
                    tool = event.tool.orEmpty(),
                    label = event.detail ?: event.tool.orEmpty(),
                    state = StepState.RUNNING,
                    detail = null,
                    output = null,
                )
                event.stepId?.let { index[it] = steps.size }
                steps += step
            }
            RunEventType.TOOL_SUCCEEDED,
            RunEventType.TOOL_FAILED,
            RunEventType.TOOL_UNVERIFIED,
            -> {
                val state = when (event.type) {
                    RunEventType.TOOL_SUCCEEDED -> StepState.SUCCEEDED
                    RunEventType.TOOL_FAILED -> StepState.FAILED
                    else -> StepState.UNVERIFIED
                }
                val position = event.stepId?.let(index::get)
                val updated = ProjectedStep(
                    id = event.stepId,
                    tool = event.tool.orEmpty(),
                    label = event.tool.orEmpty(),
                    state = state,
                    detail = event.detail,
                    output = event.payload?.let(::outputOf),
                )
                if (position != null) {
                    steps[position] = updated.copy(label = steps[position].label)
                } else {
                    steps += updated
                }
            }
            RunEventType.FILE_CHANGED -> {
                val payload = parsePayload(event.payload)
                val stored = payload?.get("diff").textOrNull()
                // An older or malformed event may have no diff text; the counts alone are not a card.
                if (payload == null || stored == null) return@forEach
                diffs += ProjectedDiff(
                    path = payload["path"].textOrNull() ?: event.detail.orEmpty(),
                    text = stored,
                    added = payload["added"].textOrNull()?.toIntOrNull() ?: 0,
                    removed = payload["removed"].textOrNull()?.toIntOrNull() ?: 0,
                    truncated = payload["truncated"].textOrNull()?.toBooleanStrictOrNull() ?: false,
                )
            }
            RunEventType.RUN_FAILED,
            RunEventType.RUN_CANCELLED,
            RunEventType.WAITING_FOR_USER,
            -> detail = event.detail
            else -> Unit
        }
    }
    return ProjectedRun(run.id, run.kind, run.title, run.state, run.created, run.updated, steps, diffs, detail)
}

private fun parsePayload(payload: String?): kotlinx.serialization.json.JsonObject? = try {
    payload?.let { Json.parseToJsonElement(it).jsonObject }
} catch (_: Exception) {
    null
}

private fun outputOf(payload: String): String? = parsePayload(payload)?.get("output").textOrNull()

/** Reads a primitive value without throwing on an unexpected object or array. */
private fun JsonElement?.textOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
