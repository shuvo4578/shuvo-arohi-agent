package dev.arohi.agent.agent

import dev.arohi.agent.data.Worker
import dev.arohi.agent.data.WorkerKind
import dev.arohi.agent.data.WorkerStore
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

const val WORKER_TOOLS_OWNER = "workers"
const val MAX_WORKER_NAME_CHARS = 60
private const val LIST_TEXT_CHARS = 300

/** Tools that let the agent start background workers, see what they really did, and stop them. */
fun workerTools(
    store: WorkerStore,
    runner: WorkerRunner,
    canResume: (String) -> Boolean = { true },
    onResumed: (String) -> Unit = {},
    onKept: (String) -> Unit = {},
    onRemoved: (String) -> Unit = {},
): List<AgentTool> = listOf(
    AgentTool(
        name = "worker_start",
        description = "Start a background worker: a separate model that works on one task by itself with tools, while " +
            "you stay free to talk. Choose the kind: 'coding' for code changes and builds, 'research' for live web " +
            "search and source-checked reports, 'general' for everything else. Up to ${WorkerKind.MAX_ACTIVE} " +
            "workers per kind is ordinary; if another is genuinely needed, first ask the user in ordinary conversation " +
            "and continue only after their reply. There is no Allow/Deny button for starting workers. The result of this " +
            "call only says the worker has started, not that its task is done. The worker knows nothing about this " +
            "conversation, so include all task details. An interrupted worker requires explicit user approval before resume; " +
            "it continues from its saved checkpoint and does not automatically retry an in-flight action.",
        parameters = schema(
            "name" to str("Short name for the worker"),
            "task" to str("The whole task, with every detail the worker needs"),
            "kind" to str(
                "The kind of work: general, coding, or research",
                enum = WorkerKind.entries.map { it.id },
            ),
            "tools" to strList("Names of the tools it may use. Leave out to give it every tool workers can use"),
            "approved_over_limit" to bool("True only after the user agreed in ordinary chat to exceed the per-kind limit"),
            required = listOf("name", "task"),
        ),
        owner = WORKER_TOOLS_OWNER,
    ) { args ->
        val name = args.need("name").trim().take(MAX_WORKER_NAME_CHARS)
        val task = args.need("task").trim()
        val kind = WorkerKind.orGeneral(args.string("kind"))
        if (name.isEmpty() || task.isEmpty()) throw ToolException("The name or the task is empty")
        val running = runner.activeOf(kind)
        val pastLimit = running >= WorkerKind.MAX_ACTIVE
        val approvedOverLimit = args.boolean("approved_over_limit") == true
        if (pastLimit && !approvedOverLimit) {
            throw ToolException(
                "$running ${kind.id} workers are already running, which is the normal limit of ${WorkerKind.MAX_ACTIVE}. " +
                    "Ask the user in this conversation whether to start one more. If they agree, start it on the next turn " +
                    "with approved_over_limit=true; do not resume this turn automatically."
            )
        }
        if (approvedOverLimit && !pastLimit) throw ToolException("approved_over_limit is only valid when the kind's limit is reached")
        val worker = try {
            runner.start(name, task, args.strings("tools"), kind, exceedApproved = approvedOverLimit)
        } catch (e: WorkerException) {
            throw ToolException(e.message ?: "The worker could not be started")
        }
        val stored = store.get(worker.id)
        checked(stored != null, "read the worker back from the database; this proves it started, not that its task is done") {
            if (stored != null) describe(stored, full = false)
        }
    },
    AgentTool(
        name = "worker_status",
        description = "Read the real state of the workers. Without an ID: all of them, newest first. With an ID: that " +
            "worker with its whole task and report. 'steps' are counted by the app from the measured tool results, " +
            "so they are the truth about what the worker did; 'report' is only what the worker's model wrote.",
        parameters = schema("id" to str("ID of one worker. Leave out to list all")),
        owner = WORKER_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val id = args.string("id")
        if (id == null) {
            val workers = store.list()
            ok { putJsonArray("workers") { workers.forEach { addJsonObject { describe(it, full = false) } } } }
        } else {
            val worker = store.get(id) ?: throw ToolException("No worker has the ID '$id'. Call worker_status without an ID to see them")
            ok { describe(worker, full = true) }
        }
    },
    AgentTool(
        name = "worker_resume",
        description = "Continue an interrupted worker from its last saved step, only after the user agrees in this conversation. The user's own words count: yes, ok, do it, কর, করে দাও are all agreement; never demand one specific word. When the app itself asked the resume question, it records that agreement, so the same worker cannot be resumed twice. If the kind already has ${WorkerKind.MAX_ACTIVE} running workers, ask first and set approved_over_limit=true only after the user agrees. A call that was already running when the app stopped is not retried automatically; its result is unverified and must be checked.",
        parameters = schema(
            "id" to str("ID of the interrupted worker"),
            "approved_over_limit" to bool("True only after the user agreed in ordinary chat to exceed the per-kind limit"),
            required = listOf("id"),
        ),
        owner = WORKER_TOOLS_OWNER,
    ) { args ->
        val id = args.need("id")
        val before = store.get(id) ?: throw ToolException("No worker has the ID '$id'. Call worker_status to see the IDs")
        if (before.status != Worker.INTERRUPTED) throw ToolException("This worker is not interrupted and waiting for resume approval")
        if (!canResume(id)) throw ToolException(
            "The app has not recorded the user's agreement for this worker yet. If the user just agreed in ordinary words, " +
                "the app records it and resumes on its own, so wait instead of asking again. Never ask the user for a specific word."
        )
        if (before.checkpoint.isBlank()) throw ToolException("This worker has no saved step checkpoint, so it cannot continue from its last step")
        val running = runner.activeOf(before.kind)
        val approvedOverLimit = args.boolean("approved_over_limit") == true
        if (running >= WorkerKind.MAX_ACTIVE && !approvedOverLimit) {
            throw ToolException(
                "$running ${before.kind.id} workers are already running, the normal limit is ${WorkerKind.MAX_ACTIVE}. " +
                    "Ask the user in this conversation before resuming another. If they agree, resume on the next turn " +
                    "with approved_over_limit=true; do not resume this turn automatically."
            )
        }
        if (approvedOverLimit && running < WorkerKind.MAX_ACTIVE) {
            throw ToolException("approved_over_limit is only valid when the kind's limit is reached")
        }
        val resumed = try {
            runner.resume(id, approved = true, exceedApproved = approvedOverLimit)
        } catch (e: WorkerException) {
            throw ToolException(e.message ?: "The worker could not be resumed")
        }
        onResumed(id)
        val stored = store.get(resumed.id)
        checked(stored != null, "read the resumed worker from the database") {
            if (stored != null) describe(stored, full = false)
        }
    },
    AgentTool(
        name = "worker_keep",
        description = "Acknowledge that the user wants an ended worker kept. It stays in the list and must not be resumed or removed unless asked later.",
        parameters = schema("id" to str("ID of the ended worker"), required = listOf("id")),
        owner = WORKER_TOOLS_OWNER,
    ) { args ->
        val id = args.need("id")
        val worker = store.get(id) ?: throw ToolException("No worker has the ID '$id'. Call worker_status without an ID to see them")
        if (worker.status == Worker.RUNNING) throw ToolException("This worker is still running; there is nothing to acknowledge as ended")
        onKept(id)
        ok { put("id", id); put("kept", true); put("status", worker.status) }
    },
    AgentTool(
        name = "worker_remove",
        description = "Remove an ended worker from the worker list only when the user clearly asks for removal. Never remove a running worker.",
        parameters = schema("id" to str("ID of the ended worker"), required = listOf("id")),
        owner = WORKER_TOOLS_OWNER,
    ) { args ->
        val id = args.need("id")
        val worker = store.get(id) ?: throw ToolException("No worker has the ID '$id'. Call worker_status without an ID to see them")
        if (worker.status == Worker.RUNNING) throw ToolException("This worker is still running; stop it first")
        checked(store.remove(id), "remove the ended worker from the worker list") {
            onRemoved(id)
            put("id", id)
            put("removed", true)
        }
    },
    AgentTool(
        name = "worker_stop",
        description = "Stop a running worker. What it already changed stays changed.",
        parameters = schema("id" to str("ID of the worker"), required = listOf("id")),
        owner = WORKER_TOOLS_OWNER,
    ) { args ->
        val id = args.need("id")
        val before = store.get(id) ?: throw ToolException("No worker has the ID '$id'. Call worker_status to see the IDs")
        if (before.status != Worker.RUNNING) throw ToolException("This worker is not running; it already ended as '${before.status}'")
        runner.stop(id)
        val now = store.get(id)
        checked(now != null && now.status != Worker.RUNNING, "read the worker back from the database") {
            if (now != null) describe(now, full = false)
        }
    },
)

/** The facts about one worker, as given to the agent. */
fun JsonObjectBuilder.describe(worker: Worker, full: Boolean) {
    put("id", worker.id)
    put("name", worker.name)
    put("kind", worker.kind.id)
    put("status", worker.status)
    put("task", if (full) worker.prompt else worker.prompt.take(LIST_TEXT_CHARS))
    putJsonObject("steps") {
        put("succeeded", worker.counts.passed)
        put("unverified", worker.counts.unverified)
        put("failed", worker.counts.failed)
    }
    if (worker.activity.isNotEmpty()) put("last_step", worker.activity)
    if (worker.result.isNotEmpty()) {
        // Only a finished worker wrote a report; otherwise the text is the app's own reason for the early end.
        val key = if (worker.status == Worker.FINISHED) "report" else "ended_because"
        put(key, if (full) worker.result else worker.result.take(LIST_TEXT_CHARS))
    }
    put("minutes_running", ((worker.finished ?: System.currentTimeMillis()) - worker.created) / 60_000)
}
