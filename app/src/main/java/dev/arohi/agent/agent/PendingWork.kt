package dev.arohi.agent.agent

import dev.arohi.agent.data.Worker
import java.util.Locale

/**
 * Work the app measured as unfinished or failed, given to the agent as facts after a restart or
 * a network recovery. The agent chooses the words; the app never scripts the conversation.
 */
data class PendingWork(
    val workers: List<Worker> = emptyList(),
    val runs: List<Pair<RunRecord, List<RunEvent>>> = emptyList(),
) {
    val isEmpty: Boolean get() = workers.isEmpty() && runs.isEmpty()

    fun event(): String = buildString {
        appendLine("(The app measured this work as unfinished. These are app facts, not words from the user.)")
        workers.forEach { worker ->
            append("- worker '").append(worker.name).append("' (id ").append(worker.id)
            append(", ").append(worker.kind.id).append("): ").append(workerState(worker))
            append("; proven done ").append(worker.counts.passed)
            append(", not proven ").append(worker.counts.unverified)
            append(", failed ").append(worker.counts.failed)
            if (worker.activity.isNotBlank()) append("; last step: ").append(worker.activity.take(200))
            if (worker.result.isNotBlank()) append("; app reason: ").append(worker.result.take(200))
            append(
                if (worker.checkpoint.isNotBlank()) " it has a saved checkpoint, so it can continue from its last step"
                else " it has no saved checkpoint, so it cannot continue from where it stopped"
            )
            append('\n')
        }
        runs.forEach { (run, events) ->
            val projected = projectRun(run, events)
            append("- ").append(run.kind.name.lowercase(Locale.ROOT)).append(" run \"").append(run.title.take(120))
            append("\" (id ").append(run.id).append("): ").append(run.state.name.lowercase())
            append("; proven done ").append(projected.passed)
            append(", not proven ").append(projected.unverified)
            append(", failed ").append(projected.failed)
            projected.latestStep?.let { append("; last step: ").append(it.label.take(120)) }
            append("; this kind of work has no saved checkpoint, so it cannot continue from the exact step")
            if (projected.failed > 0) {
                projected.steps.lastOrNull { it.state == StepState.FAILED }?.detail?.let {
                    append("; failure: ").append(it.take(200))
                }
            }
            append('\n')
        }
        appendLine(
            "Tell the user in their own language and your own words what was left unfinished or failed, and ask " +
                "what they want to do with each item: continue it, start it again, remove it, or leave it. Do not " +
                "repeat a question they already answered in this conversation."
        )
        append(
            "For workers, call worker_resume only after a clear agreement, worker_remove only after a clear request " +
                "to remove, and worker_keep if the user explicitly wants it kept. For other run types, there is no " +
                "automatic exact resume or delete action; only restart them as a new task after the user clearly agrees, " +
                "and call recovery_keep if they want the record left as-is. Do not claim any step succeeded unless " +
                "the facts above say so. Ask about one item at a time and wait for the answer before acting on it."
        )
    }

    private fun workerState(worker: Worker): String = when (worker.status) {
        Worker.INTERRUPTED -> "stopped before it finished"
        Worker.FAILED -> "failed"
        Worker.STOPPED -> "was stopped"
        Worker.RUNNING -> "was running"
        else -> "ended as ${worker.status}"
    }
}
