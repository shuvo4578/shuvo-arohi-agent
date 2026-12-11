package dev.arohi.agent.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Who owns a run: one Manager turn, one voice session, or one background worker. */
enum class RunKind { MANAGER, VOICE, WORKER, CRON }

/** How a run ended. A run stays RUNNING while any measured work may still arrive. */
enum class RunState { RUNNING, WAITING, COMPLETED, FAILED, CANCELLED }

/**
 * What the app measured, in the order it happened. The UI reads these events; the model never
 * writes them. A step is a tool call, so `STEP_STARTED` says which tool ran and its label.
 */
enum class RunEventType {
    RUN_STARTED,
    STEP_STARTED,
    TOOL_SUCCEEDED,
    TOOL_FAILED,
    TOOL_UNVERIFIED,
    OUTPUT,
    FILE_CHANGED,
    WAITING_FOR_USER,
    RETRY_SCHEDULED,
    WORKER_INTERRUPTED,
    WORKER_RESUMED,
    RUN_COMPLETED,
    RUN_FAILED,
    RUN_CANCELLED,
}

/** One immutable event. [seq] is unique inside a run, so the same event can be stored twice safely. */
class RunEvent(
    val runId: String,
    val seq: Long,
    val time: Long,
    val type: RunEventType,
    val stepId: Long? = null,
    val tool: String? = null,
    val state: String? = null,
    val detail: String? = null,
    val payload: String? = null,
)

/** The header row of a run. [state] is the last state the app measured. */
class RunRecord(
    val id: String,
    val kind: RunKind,
    val title: String,
    val state: RunState,
    val created: Long,
    val updated: Long,
)

/** The durable side of the event log. Implemented by SQLite and by an in-memory store in tests. */
interface RunEventStore {
    suspend fun ensureRun(run: RunRecord)
    suspend fun updateRun(runId: String, state: RunState, updated: Long)
    suspend fun maxSeq(runId: String): Long
    suspend fun maxStepId(runId: String): Long
    suspend fun add(event: RunEvent)
    suspend fun trim(runId: String, keep: Int)
    suspend fun trimRuns(keep: Int)
    suspend fun events(runId: String): List<RunEvent>
    suspend fun recentRuns(limit: Int): List<RunRecord>
    suspend fun recoveryCandidates(): List<RunRecord>
    suspend fun markStaleRunsWaiting()
    suspend fun run(runId: String): RunRecord?
}

const val MAX_EVENTS_PER_RUN = 500
const val MAX_RUNS = 60
const val MAX_EVENT_PAYLOAD_CHARS = 9_000
const val MAX_EVENT_DETAIL_CHARS = 500

/** Starts runs and opens a handle that serialises its own sequence numbers. */
class RunEventRecorder(
    private val store: RunEventStore,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after a measured event is stored, so an open screen can refresh. */
    private val onChange: () -> Unit = {},
    /** Called when persistence fails; monitoring must never stop real work. */
    private val onError: (Throwable) -> Unit = {},
) {
    suspend fun start(kind: RunKind, title: String, runId: String = newRunId()): RunHandle {
        val now = clock()
        guard(Unit) {
            store.ensureRun(RunRecord(runId, kind, title.take(MAX_TITLE_CHARS), RunState.RUNNING, now, now))
            store.trimRuns(MAX_RUNS)
        }
        val handle = open(runId, kind)
        handle.event(RunEventType.RUN_STARTED, detail = title.take(MAX_TITLE_CHARS))
        return handle
    }

    /** Continues the same run after a process restart; the old events stay. */
    suspend fun resume(kind: RunKind, runId: String, title: String): RunHandle {
        val now = clock()
        guard(Unit) {
            store.ensureRun(RunRecord(runId, kind, title.take(MAX_TITLE_CHARS), RunState.RUNNING, now, now))
            store.updateRun(runId, RunState.RUNNING, now)
        }
        val handle = open(runId, kind)
        handle.event(RunEventType.WORKER_RESUMED, detail = title.take(MAX_TITLE_CHARS))
        return handle
    }

    /** Records a worker that the app found interrupted before opening a new handle. */
    suspend fun interrupted(runId: String, title: String, detail: String) {
        val now = clock()
        guard(Unit) {
            store.ensureRun(RunRecord(runId, RunKind.WORKER, title.take(MAX_TITLE_CHARS), RunState.WAITING, now, now))
        }
        open(runId, RunKind.WORKER).event(RunEventType.WORKER_INTERRUPTED, detail = detail, finish = RunState.WAITING)
    }

    private suspend fun open(runId: String, kind: RunKind): RunHandle {
        val seq = guard(0L) { store.maxSeq(runId) }
        val step = guard(0L) { store.maxStepId(runId) }
        return RunHandle(runId, kind, store, clock, seq, step, onChange, onError)
    }

    /** Marks process-bound work left running by a previous process as awaiting a user decision. */
    suspend fun markStaleRunsWaiting() {
        guard(Unit) { store.markStaleRunsWaiting() }
    }

    /** Durable nonterminal/failed work that may need a user decision after recovery. */
    suspend fun recoveryCandidates(): List<Pair<RunRecord, List<RunEvent>>> {
        val runs = guard(emptyList<RunRecord>()) { store.recoveryCandidates() }
        return runs.map { run -> run to guard(emptyList<RunEvent>()) { store.events(run.id) } }
    }

    /** The newest runs with their events, for the on-screen timeline. */
    suspend fun recent(limit: Int): List<Pair<RunRecord, List<RunEvent>>> {
        val runs = guard(emptyList<RunRecord>()) { store.recentRuns(limit) }
        return runs.map { run -> run to guard(emptyList<RunEvent>()) { store.events(run.id) } }
    }

    private suspend fun <T> guard(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e)
        fallback
    }

    private companion object {
        const val MAX_TITLE_CHARS = 120
        fun newRunId(): String = UUID.randomUUID().toString().take(12)
    }
}

/**
 * One run's writer. Only its owner appends, so sequence numbers and step ids are serialised.
 * Every method keeps going after a storage error and reports it through [onError].
 */
class RunHandle internal constructor(
    val id: String,
    val kind: RunKind,
    private val store: RunEventStore,
    private val clock: () -> Long,
    initialSeq: Long,
    initialStepId: Long,
    private val onChange: () -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val lock = Mutex()
    private var seq = initialSeq
    private var nextStepId = initialStepId
    private var finished = false

    suspend fun note(type: RunEventType, detail: String? = null, payload: String? = null, stepId: Long? = null, tool: String? = null) {
        event(type, stepId = stepId, tool = tool, detail = detail, payload = payload)
    }

    /** Opens a step and tells the app which tool is about to run. */
    suspend fun startStep(tool: String, label: String): Long? = try {
        lock.withLock {
            if (finished) return@withLock null
            val step = ++nextStepId
            append(RunEventType.STEP_STARTED, step, tool, null, label, null)
            step
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e)
        null
    }

    /** Closes a step with the state the execution layer measured. */
    suspend fun endStep(stepId: Long?, tool: String, state: StepState, detail: String?, payload: String?) {
        val type = when (state) {
            StepState.SUCCEEDED -> RunEventType.TOOL_SUCCEEDED
            StepState.FAILED -> RunEventType.TOOL_FAILED
            StepState.UNVERIFIED -> RunEventType.TOOL_UNVERIFIED
            StepState.RUNNING -> RunEventType.OUTPUT
        }
        event(type, stepId = stepId, tool = tool, state = state.label, detail = detail, payload = payload)
    }

    /** A call the registry refused before it could run: still a measured failed step. */
    suspend fun refusedStep(tool: String, detail: String) {
        val step = startStep(tool, tool)
        endStep(step, tool, StepState.FAILED, detail, null)
    }

    /**
     * A file diff captured by the exact successful file-tool call that changed it. The payload is
     * valid JSON even when the diff is cut: a broken payload would silently lose the card.
     */
    suspend fun fileChanged(stepId: Long?, tool: String, result: JsonObject) {
        val originalPath = result.string("path").orEmpty()
        val path = originalPath.take(MAX_EVENT_DETAIL_CHARS)
        val full = result.string("diff").orEmpty()
        var kept = full
        while (true) {
            val payload = buildJsonObject {
                put("path", path)
                put("diff", kept)
                put("added", result.integer("added") ?: 0)
                put("removed", result.integer("removed") ?: 0)
                put("truncated", (result.boolean("diff_truncated") ?: false) || kept.length < full.length || path.length < originalPath.length)
            }.toString()
            if (payload.length <= MAX_EVENT_PAYLOAD_CHARS) {
                event(
                    RunEventType.FILE_CHANGED,
                    stepId = stepId,
                    tool = tool,
                    state = "changed",
                    detail = path,
                    payload = payload,
                )
                return
            }
            val shorter = kept.take((kept.length * 3) / 4)
            kept = shorter.substringBeforeLast('\n', shorter)
        }
    }

    suspend fun finish(state: RunState, detail: String? = null) {
        if (state == RunState.RUNNING) return
        val type = when (state) {
            RunState.COMPLETED -> RunEventType.RUN_COMPLETED
            RunState.FAILED -> RunEventType.RUN_FAILED
            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
            RunState.WAITING -> RunEventType.WAITING_FOR_USER
            RunState.RUNNING -> return
        }
        event(type, detail = detail, finish = state)
    }

    private fun changed() {
        try {
            onChange()
        } catch (e: Exception) {
            onError(e)
        }
    }

    internal suspend fun event(
        type: RunEventType,
        stepId: Long? = null,
        tool: String? = null,
        state: String? = null,
        detail: String? = null,
        payload: String? = null,
        finish: RunState? = null,
    ) {
        try {
            lock.withLock {
                if (finished) return
                if (finish != null) finished = true
                append(type, stepId, tool, state, detail, payload)
                if (finish != null) {
                    store.updateRun(id, finish, clock())
                    changed()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e)
        }
    }

    /** Must be called while [lock] is held. */
    private suspend fun append(type: RunEventType, stepId: Long?, tool: String?, state: String?, detail: String?, payload: String?) {
        val next = ++seq
        store.add(
            RunEvent(
                runId = id,
                seq = next,
                time = clock(),
                type = type,
                stepId = stepId,
                tool = tool,
                state = state,
                detail = detail?.take(MAX_EVENT_DETAIL_CHARS),
                payload = payload?.take(MAX_EVENT_PAYLOAD_CHARS),
            ),
        )
        store.trim(id, MAX_EVENTS_PER_RUN)
        changed()
    }
}

/**
 * The part of a tool result the UI may show: measured state, error/evidence, exit code and
 * command output. File contents and fetched pages are deliberately left out.
 */
fun measuredPayload(result: JsonObject): String? {
    val keys = listOf(
        "error", "evidence", "exit_code", "timed_out", "duration_ms",
        "output", "path", "bytes", "change", "truncated", "same_error_count", "previous_step", "fallback_sandbox",
    )
    val picked = keys.mapNotNull { key -> result[key]?.let { key to it } }
    if (picked.isEmpty()) return null
    val text = JsonObject(picked.toMap()).toString()
    return text.take(MAX_EVENT_PAYLOAD_CHARS)
}
