package dev.arohi.agent.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLedgerTest {
    private val noArgs = JsonObject(emptyMap())

    private fun tool(name: String, readOnly: Boolean = false, run: suspend (JsonObject) -> JsonObject) =
        AgentTool(name = name, description = "", readOnly = readOnly, run = run)

    private fun registry(ledger: TaskLedger, vararg tools: AgentTool) =
        ToolRegistry(ledger).also { it.registerAll(tools.toList()) }

    @Test
    fun aChangeWithoutItsOwnCheckIsUnverified() {
        val stamped = stampResult(ok(), readOnly = false)
        assertEquals("unverified", stamped.string("state"))
        assertEquals(false, stamped.boolean("verified"))
    }

    @Test
    fun aReadProvesItself() {
        assertEquals("succeeded", stampResult(ok(), readOnly = true).string("state"))
    }

    @Test
    fun aFailureIsNeverVerifiedEvenWhenTheToolSaysSo() {
        val lying = buildJsonObject {
            put("ok", false)
            put("verified", true)
            put("state", "succeeded")
        }
        val stamped = stampResult(lying, readOnly = true)
        assertEquals("failed", stamped.string("state"))
        assertEquals(false, stamped.boolean("verified"))
    }

    @Test
    fun aResultWithoutOkCountsAsFailed() {
        assertEquals("failed", stampResult(noArgs, readOnly = true).string("state"))
    }

    @Test
    fun aTaskWithOnlyProvenStepsPasses() = runBlocking {
        val ledger = TaskLedger()
        val tools = registry(ledger, tool("write") { ok { put("verified", true) } })
        ledger.startTask("save a note")
        tools.call("write", noArgs)
        assertEquals(TaskState.PASSED, ledger.finishTask()?.state)
    }

    @Test
    fun aFailedStepKeepsTheTaskFromPassing() = runBlocking {
        val ledger = TaskLedger()
        val tools = registry(ledger, tool("write") { throw ToolException("disk full") })
        val task = ledger.startTask("save a note")
        val result = tools.call("write", noArgs)
        assertEquals("failed", result.string("state"))
        assertEquals("disk full", ledger.problemsOf(task.id).single().detail)
        assertEquals(TaskState.PROBLEMS, ledger.finishTask()?.state)
    }

    @Test
    fun anUnverifiedStepKeepsTheTaskFromPassing() = runBlocking {
        val ledger = TaskLedger()
        val tools = registry(ledger, tool("send") { ok() })
        ledger.startTask("send a message")
        tools.call("send", noArgs)
        assertEquals(TaskState.PROBLEMS, ledger.finishTask()?.state)
    }

    @Test
    fun aLaterPassOfTheSameStepMakesAFailureGood() = runBlocking {
        val ledger = TaskLedger()
        var attempts = 0
        val tools = registry(
            ledger,
            tool("write") { if (attempts++ == 0) throw ToolException("busy") else ok { put("verified", true) } },
        )
        ledger.startTask("save a note")
        tools.call("write", noArgs)
        tools.call("write", noArgs)
        assertEquals(TaskState.PASSED, ledger.finishTask()?.state)
    }

    @Test
    fun theNextResultCarriesThePreviousFailure() = runBlocking {
        val ledger = TaskLedger()
        val tools = registry(
            ledger,
            tool("open") { throw ToolException("no network") },
            tool("search", readOnly = true) { ok() },
        )
        ledger.startTask("find a song")
        tools.call("open", noArgs)
        val result = tools.call("search", noArgs)
        val previous = result["previous_step"] as JsonObject
        assertEquals("open", previous.string("name"))
        assertEquals("failed", previous.string("state"))
    }

    @Test
    fun aTaskWithNoStepsIsNotPassed() {
        val ledger = TaskLedger()
        ledger.startTask("do something")
        assertEquals(TaskState.NOTHING_DONE, ledger.finishTask()?.state)
    }

    @Test
    fun aTaskStaysOpenWhileAStepRuns() {
        val ledger = TaskLedger()
        ledger.startTask("long job")
        val step = ledger.begin("download")
        assertEquals(TaskState.OPEN, ledger.finishTask()?.state)
        ledger.end(step, StepState.SUCCEEDED, "")
        assertEquals(TaskState.PASSED, ledger.finishTask()?.state)
    }

    @Test
    fun startingANewTaskAbandonsTheOpenOne() {
        val ledger = TaskLedger()
        ledger.startTask("first")
        val second = ledger.startTask("second")
        assertEquals(second.id, ledger.currentTask()?.id)
        assertNull(ledger.finishTask()?.takeIf { it.title == "first" })
    }

    @Test
    fun anUnknownToolFails() = runBlocking {
        val result = registry(TaskLedger()).call("nope", noArgs)
        assertEquals("failed", result.string("state"))
        assertTrue(result.string("error").orEmpty().contains("nope"))
    }

    @Test
    fun checkedResultCountsAsVerified() {
        val result = stampResult(checked(true, "read it back"), readOnly = false)
        assertEquals("succeeded", result.string("state"))
        assertEquals("read it back", result.string("evidence"))
    }

    @Test(expected = ToolException::class)
    fun checkedFailsWhenTheChangeIsNotThere() {
        checked(false, "read it back")
    }

    @Test
    fun onlyExactAppMeasuredSuccessfulEvidenceIsAccepted() {
        val ledger = TaskLedger()
        val proof = "read the value back from storage"
        ledger.end(ledger.begin("save"), StepState.SUCCEEDED, proof)
        assertEquals(proof, ledger.verifiedEvidence(proof))
        assertNull(ledger.verifiedEvidence("the save succeeded"))
        assertNull(ledger.verifiedEvidence(""))
    }

    @Test
    fun evidenceFromAnOlderStepCannotBeReused() {
        val ledger = TaskLedger()
        val proof = "read the value back from storage"
        ledger.end(ledger.begin("save"), StepState.SUCCEEDED, proof)
        ledger.end(ledger.begin("later"), StepState.SUCCEEDED, "checked a different result")
        assertNull(ledger.verifiedEvidence(proof))
    }

    @Test
    fun failedEvidenceIsNotAccepted() {
        val ledger = TaskLedger()
        val proof = "read the value back from storage"
        ledger.end(ledger.begin("save"), StepState.FAILED, proof)
        assertNull(ledger.verifiedEvidence(proof))
    }

    @Test
    fun countsTheSameFailureInARow() {
        val ledger = TaskLedger()
        val first = ledger.begin("send")
        ledger.end(first, StepState.FAILED, "no network")
        val second = ledger.begin("send")
        ledger.end(second, StepState.FAILED, "no network")
        assertEquals(2, ledger.failedInARow(second))
    }

    @Test
    fun aDifferentErrorStartsTheCountAgain() {
        val ledger = TaskLedger()
        ledger.end(ledger.begin("send"), StepState.FAILED, "no network")
        val second = ledger.begin("send")
        ledger.end(second, StepState.FAILED, "bad address")
        assertEquals(1, ledger.failedInARow(second))
        val third = ledger.begin("send")
        ledger.end(third, StepState.SUCCEEDED, "")
        assertEquals(0, ledger.failedInARow(third))
    }
}
