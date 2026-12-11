package dev.arohi.agent.agent

import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.Endpoint
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.data.SettingsStore
import dev.arohi.agent.data.Worker
import dev.arohi.agent.data.WorkerCheckpoint
import dev.arohi.agent.data.WorkerKind
import dev.arohi.agent.data.WorkerStore
import dev.arohi.agent.net.ApiException
import dev.arohi.agent.net.ModelApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** A worker could not be started. The message is safe to show. */
class WorkerException(message: String) : Exception(message)

/**
 * Starts, stops and explicitly resumes workers. A process restart marks a task interrupted; it does
 * not resume automatically. Resume continues from the last saved checkpoint, never from the start.
 */
class WorkerRunner(
    private val store: WorkerStore,
    private val api: ModelApi,
    private val settings: SettingsStore,
    private val vault: SecretVault,
    private val tools: ToolRegistry,
    private val log: AppLog,
    private val scope: CoroutineScope,
    private val lessonStore: dev.arohi.agent.data.LessonStore? = null,
    /** Reads the editable rules for a worker kind; null keeps only the built-in facts. */
    private val files: InstructionFiles? = null,
    /** Durable measured events; null keeps the old behaviour in small tests. */
    private val runEvents: RunEventRecorder? = null,
) {
    /** Called with the stored worker every time one ends, however it ended. */
    var onEnded: (Worker) -> Unit = {}

    private val jobs = ConcurrentHashMap<String, Job>()
    private val kinds = ConcurrentHashMap<String, WorkerKind>()
    private val resumingIds = ConcurrentHashMap.newKeySet<String>()
    private val _active = MutableStateFlow(0)

    /** How many workers are running right now, over all kinds. */
    val active: StateFlow<Int> = _active

    /** The tools a worker can be given: everything but starting workers and the voice agent's own task record. */
    fun usableTools(): List<AgentTool> = tools.workerTools()

    /** How many workers of [kind] are running right now. */
    fun activeOf(kind: WorkerKind): Int = kinds.values.count { it == kind }

    /**
     * Starts a worker on [task]. With [toolNames] empty it gets every usable tool.
     * Past [WorkerKind.MAX_ACTIVE] workers of [kind], [exceedApproved] must be true after the
     * user agreed in ordinary conversation; there is no Allow button for this.
     * @throws WorkerException when it cannot start; nothing is stored then.
     */
    suspend fun start(
        name: String,
        task: String,
        toolNames: List<String> = emptyList(),
        kind: WorkerKind = WorkerKind.GENERAL,
        exceedApproved: Boolean = false,
    ): Worker {
        val config = settings.current()
        if (config.killSwitch) throw WorkerException("The kill switch is on, so no worker may run")
        val endpoint = config.worker
        if (endpoint.url.isBlank() || endpoint.model.isBlank()) {
            throw WorkerException("No worker model is set. Its address and model name are entered by the user in AI Models")
        }
        val running = activeOf(kind)
        if (running >= WorkerKind.MAX_ACTIVE && !exceedApproved) {
            throw WorkerException(
                "$running ${kind.id} workers are already running, the normal limit is ${WorkerKind.MAX_ACTIVE}; " +
                    "ask the user in conversation before starting one more",
            )
        }
        val usable = usableTools()
        val unknown = toolNames.filter { wanted -> usable.none { it.name == wanted } }
        if (unknown.isNotEmpty()) {
            throw WorkerException("These tools do not exist or are closed to workers: ${unknown.joinToString()}")
        }
        val chosen = if (toolNames.isEmpty()) usable else usable.filter { it.name in toolNames }
        val key = vault.get(endpoint.keyName).orEmpty()
        val worker = store.create(name, task, kind, chosen.map { it.name })
        launchWorker(worker, endpoint, key, chosen, resumed = false)
        return worker
    }

    /** Continues an interrupted task from its checkpoint, only after explicit user approval. */
    suspend fun resume(id: String, approved: Boolean, exceedApproved: Boolean = false): Worker {
        if (!approved) throw WorkerException("The user did not approve resuming this worker")
        val interrupted = store.get(id) ?: throw WorkerException("No worker has the ID '$id'")
        if (interrupted.status != Worker.INTERRUPTED) throw WorkerException("This worker is not waiting to resume")
        if (interrupted.checkpoint.isBlank()) {
            throw WorkerException("This worker has no saved step checkpoint, so it cannot continue from its last step. Start a new worker")
        }
        val config = settings.current()
        if (config.killSwitch) throw WorkerException("The kill switch is on, so no worker may run")
        val endpoint = config.worker
        if (endpoint.url.isBlank() || endpoint.model.isBlank()) {
            throw WorkerException("No worker model is set. Its address and model name are entered by the user in AI Models")
        }
        val reserved = synchronized(resumingIds) { resumingIds.add(id) }
        if (!reserved) throw WorkerException("This worker is already being resumed")
        try {
            return resumeReserved(interrupted, endpoint, exceedApproved)
        } finally {
            synchronized(resumingIds) { resumingIds.remove(id) }
        }
    }

    private suspend fun resumeReserved(interrupted: Worker, endpoint: Endpoint, exceedApproved: Boolean): Worker {
        val kind = interrupted.kind
        val running = activeOf(kind)
        if (running >= WorkerKind.MAX_ACTIVE && !exceedApproved) {
            throw WorkerException(
                "$running ${kind.id} workers are already running, the normal limit is ${WorkerKind.MAX_ACTIVE}; " +
                    "ask the user before resuming one more",
            )
        }
        if (jobs.containsKey(interrupted.id)) throw WorkerException("This worker is already running")
        val usable = usableTools()
        if ("__unknown__" in interrupted.allowedTools) {
            throw WorkerException("The previous worker's tool scope is unknown; continuing it safely cannot be guaranteed")
        }
        val chosen = usable.filter { it.name in interrupted.allowedTools }
        val missing = interrupted.allowedTools - chosen.map { it.name }.toSet()
        if (missing.isNotEmpty()) throw WorkerException("Previously allowed tools are unavailable: ${missing.joinToString()}")
        val worker = store.resume(interrupted.id) ?: throw WorkerException("This worker is no longer waiting to resume")
        launchWorker(worker, endpoint, vault.get(endpoint.keyName).orEmpty(), chosen, resumed = true)
        return worker
    }

    private fun launchWorker(worker: Worker, endpoint: Endpoint, key: String, chosen: List<AgentTool>, resumed: Boolean) {
        val kind = worker.kind
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                work(worker, endpoint, key, chosen, resumed)
            } finally {
                jobs.remove(worker.id)
                kinds.remove(worker.id)
                _active.update { it - 1 }
            }
        }
        jobs[worker.id] = job
        kinds[worker.id] = kind
        _active.update { it + 1 }
        job.start()
        log.info(TAG, "Worker '${worker.name}' (${worker.id}, ${kind.id}) started with ${chosen.size} tools")
    }

    /** Stops a running worker and waits until it has ended. Returns false when it is not running. */
    suspend fun stop(id: String): Boolean {
        val job = jobs[id] ?: return false
        job.cancelAndJoin()
        return true
    }

    private suspend fun work(worker: Worker, endpoint: Endpoint, key: String, chosen: List<AgentTool>, resumed: Boolean) {
        val runId = "worker:${worker.id}"
        val run = runEvents?.let {
            if (resumed) it.resume(RunKind.WORKER, runId, worker.name)
            else it.start(RunKind.WORKER, worker.name, runId)
        }
        val declarations = chosen.map(::openAiTool)
        val kindRules = worker.kind.rulesFile()?.let { rule -> files?.read(rule)?.trim().orEmpty() }.orEmpty()
        val relevantLessons = lessonStore?.search(worker.prompt, 3).orEmpty()
        relevantLessons.forEach { lessonStore?.markUsed(it.id) }
        val taskWithLessons = if (relevantLessons.isEmpty()) worker.prompt else buildString {
            append("Verified lessons relevant to this task (reference only):\n")
            relevantLessons.forEach { append("- ").append(it.trigger).append(": ").append(it.fix).append(" [").append(it.evidence).append("]\n") }
            append("\nTask:\n").append(worker.prompt)
        }
        val checkpoint = WorkerCheckpoint.parse(worker.checkpoint)
        if (worker.checkpoint.isNotBlank() && checkpoint == null) {
            val reason = "The saved worker checkpoint is unreadable, so the task was not continued"
            finish(worker, Worker.FAILED, reason)
            run?.finish(RunState.FAILED, reason)
            return
        }
        val loop = WorkerLoop(
            tools = tools,
            allowed = chosen.map { it.name }.toSet(),
            ask = { messages ->
                withModelRetry(run) {
                    api.chat(endpoint.url, key, endpoint.model, messages, declarations).also {
                        log.recordUsage("worker", endpoint.model, it.inputTokens, it.outputTokens)
                    }
                }
            },
            onStep = { activity, counts ->
                store.progress(worker.id, activity, counts)
                run?.note(RunEventType.OUTPUT, detail = activity)
            },
            run = run,
            onCheckpoint = { saved -> store.saveCheckpoint(worker.id, saved) },
            verifiedLessonSink = { trigger, mistake, fix, evidence -> lessonStore?.saveVerified(trigger, mistake, fix, evidence) },
        )
        val end = try {
            loop.run(taskWithLessons, kindRules, checkpoint)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                finish(worker, Worker.STOPPED, "Stopped before it finished")
                run?.finish(RunState.CANCELLED, "stopped before it finished")
            }
            throw e
        } catch (e: ApiException) {
            WorkerEnd(false, "The worker's model answered with an error: ${e.message}")
        } catch (e: IOException) {
            WorkerEnd(false, "The worker's model could not be reached: ${e.message}")
        }
        finish(worker, if (end.finished) Worker.FINISHED else Worker.FAILED, end.text)
        run?.finish(if (end.finished) RunState.COMPLETED else RunState.FAILED, end.text)
    }

    private suspend fun finish(worker: Worker, status: String, result: String) {
        store.finish(worker.id, status, result)
        log.info(TAG, "Worker '${worker.name}' (${worker.id}) ended: $status")
        store.get(worker.id)?.let(onEnded)
    }

    private companion object {
        const val TAG = "workers"
    }
}

/** The editable rules file that governs this kind of worker, or null when it has no extra rules. */
fun WorkerKind.rulesFile(): InstructionFile? = when (this) {
    WorkerKind.GENERAL -> null
    WorkerKind.CODING -> InstructionFile.CODING_WORKER
    WorkerKind.RESEARCH -> InstructionFile.RESEARCH_WORKER
}
