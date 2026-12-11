package dev.arohi.agent.agent

import dev.arohi.agent.chat.AgentProblem
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.chat.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IconStatusTest {
    private fun facts(
        state: AgentState = AgentState.IDLE,
        link: LinkState = LinkState.CONNECTED,
        problem: AgentProblem? = null,
        killSwitch: Boolean = false,
        approvalPending: Boolean = false,
        runningTool: String? = null,
        lastEnd: StepState? = null,
        workers: Int = 0,
    ) = StatusFacts(state, link, problem, killSwitch, approvalPending, runningTool, lastEnd, workers)

    @Test
    fun offAndReadyAreIdle() {
        val off = iconStatus(facts(state = AgentState.OFFLINE, link = LinkState.OFFLINE))
        assertEquals("Off", off.text)
        assertTrue(off.idle)
        assertTrue(iconStatus(facts()).idle)
        assertEquals("Ready", iconStatus(facts()).text)
    }

    @Test
    fun anApprovalRequestComesBeforeWork() {
        val status = iconStatus(facts(approvalPending = true, runningTool = "adb_shell"))
        assertEquals("Waiting for approval", status.text)
        assertTrue(status.urgent)
    }

    @Test
    fun aRunningToolIsShownAsWork() {
        assertEquals("Running command", iconStatus(facts(state = AgentState.THINKING, runningTool = "adb_shell")).text)
        assertEquals("Using plugin: web", iconStatus(facts(runningTool = "plugin_call web fetch")).text)
        assertEquals("Using skill: notes", iconStatus(facts(runningTool = "skill_run_tool notes add")).text)
        assertFalse(iconStatus(facts(runningTool = "cron_save")).urgent)
    }

    @Test
    fun onlyAProvenEndIsDone() {
        assertEquals("Done", iconStatus(facts(lastEnd = StepState.SUCCEEDED)).text)
        assertEquals("Ready", iconStatus(facts(lastEnd = StepState.UNVERIFIED)).text)
        assertEquals("Failed", iconStatus(facts(lastEnd = StepState.FAILED)).text)
    }

    @Test
    fun problemsAreUrgent() {
        assertTrue(iconStatus(facts(problem = AgentProblem.MIC_BLOCKED)).urgent)
        assertEquals("API key missing", iconStatus(facts(problem = AgentProblem.API_KEY_MISSING)).text)
        assertEquals("Kill switch active", iconStatus(facts(killSwitch = true, problem = AgentProblem.FAILED)).text)
    }

    @Test
    fun longTextIsCutToOneShortLine() {
        val cut = clipStatus("Using plugin: a-very-long-plugin-name-here")
        assertEquals(STATUS_TEXT_CHARS, cut.length)
        assertTrue(cut.endsWith("..."))
        assertEquals("Ready", clipStatus("Ready"))
    }
}
