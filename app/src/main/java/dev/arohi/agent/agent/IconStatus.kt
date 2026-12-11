package dev.arohi.agent.agent

import dev.arohi.agent.chat.AgentProblem
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.chat.LinkState

/** Which colour and movement the floating icon uses. */
enum class StatusTone { OFF, LISTENING, THINKING, SPEAKING, WORKING, WAITING, DONE, FAILED }

/** Everything the app really knows right now that the floating icon may show. */
class StatusFacts(
    val state: AgentState,
    val link: LinkState,
    val problem: AgentProblem?,
    val killSwitch: Boolean,
    val approvalPending: Boolean,
    /** Label of a tool call that has not ended yet, or null. */
    val runningTool: String?,
    /** How the last tool call ended, while that is still fresh; null otherwise. */
    val lastEnd: StepState?,
    val workers: Int,
)

/**
 * The one status the floating icon shows. [urgent] makes a hidden icon show itself; with [idle]
 * the text fades away after a few seconds.
 */
data class IconStatus(val text: String, val tone: StatusTone, val urgent: Boolean = false, val idle: Boolean = false)

const val STATUS_TEXT_CHARS = 30

/** Cuts [text] to one short line, ending in "..." when something was cut. */
fun clipStatus(text: String): String =
    if (text.length <= STATUS_TEXT_CHARS) text else text.take(STATUS_TEXT_CHARS - 3).trimEnd() + "..."

/** Picks the status from the facts. Things that need the user come first, then work, then the basic state. */
fun iconStatus(facts: StatusFacts): IconStatus = when {
    facts.killSwitch -> IconStatus("Kill switch active", StatusTone.FAILED, urgent = true)
    facts.approvalPending -> IconStatus("Waiting for approval", StatusTone.WAITING, urgent = true)
    facts.problem == AgentProblem.API_KEY_MISSING -> IconStatus("API key missing", StatusTone.FAILED, urgent = true)
    facts.problem == AgentProblem.MIC_BLOCKED -> IconStatus("Mic blocked", StatusTone.FAILED, urgent = true)
    facts.problem == AgentProblem.FAILED -> IconStatus("Failed", StatusTone.FAILED, urgent = true)
    facts.runningTool != null -> IconStatus(clipStatus(workText(facts.runningTool)), StatusTone.WORKING)
    facts.lastEnd == StepState.FAILED -> IconStatus("Failed", StatusTone.FAILED, urgent = true)
    facts.lastEnd == StepState.SUCCEEDED -> IconStatus("Done", StatusTone.DONE)
    facts.link == LinkState.RECONNECTING -> IconStatus("Reconnecting...", StatusTone.WAITING)
    facts.state == AgentState.CONNECTING -> IconStatus("Starting...", StatusTone.WAITING)
    facts.state == AgentState.SPEAKING -> IconStatus("Speaking", StatusTone.SPEAKING)
    facts.state == AgentState.THINKING -> IconStatus("Thinking", StatusTone.THINKING)
    facts.state == AgentState.LISTENING -> IconStatus("Listening", StatusTone.LISTENING)
    facts.workers > 0 -> IconStatus("Workers running: ${facts.workers}", StatusTone.WORKING)
    facts.state == AgentState.IDLE -> IconStatus("Ready", StatusTone.LISTENING, idle = true)
    else -> IconStatus("Off", StatusTone.OFF, idle = true)
}

/** Says what a running tool call is, from its ledger label: the tool name and then its label arguments. */
private fun workText(label: String): String {
    val parts = label.split(' ')
    val target = parts.getOrNull(1)
    return when (parts.first()) {
        "adb_shell" -> "Running command"
        "web_search" -> "Searching web"
        "web_read" -> "Reading web page"
        "web_map" -> "Mapping site"
        "web_crawl" -> "Crawling site"
        "web_research" -> "Starting research"
        "web_research_status" -> "Checking research"
        "plugin_call" -> if (target == "termux") "Running command" else "Using plugin: ${target.orEmpty()}"
        "skill_run_tool" -> "Using skill: ${target.orEmpty()}"
        "memory_add", "memory_update", "memory_delete" -> "Saving memory"
        "instruction_write" -> "Writing instruction file"
        "lesson" -> "Searching lessons"
        else -> "Working: ${parts.first().replace('_', ' ')}"
    }
}
