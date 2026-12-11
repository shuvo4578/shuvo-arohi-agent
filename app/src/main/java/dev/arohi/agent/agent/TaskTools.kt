package dev.arohi.agent.agent

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

const val TASK_TOOLS_OWNER = "tasks"

/** Tools that let the agent read the ledger. They report facts; none of them can change a step's state. */
fun taskTools(ledger: TaskLedger): List<AgentTool> = listOf(
    AgentTool(
        name = "task_start",
        description = "Open a task in the ledger before work that needs one or more tool calls. " +
            "Every tool call after it is recorded as a step of this task, with the state the app's code measured.",
        parameters = schema("title" to str("What the user asked for, in a few words"), required = listOf("title")),
        owner = TASK_TOOLS_OWNER,
        recorded = false,
    ) { args ->
        val task = ledger.startTask(args.need("title"))
        ok {
            put("task_id", task.id)
            put("verified", true)
        }
    },
    AgentTool(
        name = "task_status",
        description = "Read the ledger: the real state of the current task and of each step " +
            "(running, succeeded, failed, unverified). The app's code wrote it, so it is the truth about what happened. " +
            "The ledger is empty after the app restarts.",
        owner = TASK_TOOLS_OWNER,
        readOnly = true,
        recorded = false,
    ) {
        val task = ledger.currentTask()
        ok { describe(ledger, task) }
    },
    AgentTool(
        name = "task_finish",
        description = "Close the open task. The app's code decides the outcome from the steps: " +
            "passed, has_problems (a step failed or could not be verified), nothing_done, or still open while a step runs. " +
            "Only 'passed' means the work is proven done.",
        owner = TASK_TOOLS_OWNER,
        readOnly = true,
        recorded = false,
    ) {
        val task = ledger.finishTask() ?: throw ToolException("No task is open")
        ok { describe(ledger, task) }
    },
)

private fun JsonObjectBuilder.describe(ledger: TaskLedger, task: LedgerTask?) {
    if (task != null) {
        put("task_id", task.id)
        put("title", task.title)
        put("task_state", task.state.label)
        put("problem_count", ledger.problemsOf(task.id).size)
    }
    putJsonArray(if (task != null) "steps" else "recent_steps") {
        ledger.stepsOf(task?.id).forEach { step ->
            addJsonObject {
                put("name", step.label)
                put("state", step.state.label)
                if (step.detail.isNotEmpty()) put("detail", step.detail)
            }
        }
    }
}
