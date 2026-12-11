package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunProjectionTest {
    private val run = RunRecord(
        id = "run-1",
        kind = RunKind.MANAGER,
        title = "fix the note",
        state = RunState.COMPLETED,
        created = 10L,
        updated = 40L,
    )

    private fun event(
        seq: Long,
        type: RunEventType,
        stepId: Long? = null,
        tool: String? = null,
        detail: String? = null,
        payload: String? = null,
    ) = RunEvent(
        runId = run.id,
        seq = seq,
        time = seq,
        type = type,
        stepId = stepId,
        tool = tool,
        detail = detail,
        payload = payload,
    )

    @Test
    fun aStepKeepsItsStartLabelAndItsMeasuredEnd() {
        val projected = projectRun(
            run,
            listOf(
                event(1, RunEventType.STEP_STARTED, stepId = 1, tool = "files.write", detail = "files.write notes.txt"),
                event(
                    2,
                    RunEventType.TOOL_SUCCEEDED,
                    stepId = 1,
                    tool = "files.write",
                    detail = "read the file back",
                    payload = """{"output":"wrote 4 bytes"}""",
                ),
            ),
        )

        assertEquals(1, projected.steps.size)
        assertEquals("files.write notes.txt", projected.steps[0].label)
        assertEquals(StepState.SUCCEEDED, projected.steps[0].state)
        assertEquals("wrote 4 bytes", projected.steps[0].output)
        assertEquals(1, projected.passed)
    }

    @Test
    fun runTitleUsesMeasuredStepLabelsAndNeverThePrompt() {
        val projected = projectRun(
            run,
            listOf(
                event(1, RunEventType.STEP_STARTED, stepId = 1, tool = "files.read", detail = "files.read notes.txt"),
                event(2, RunEventType.TOOL_SUCCEEDED, stepId = 1, tool = "files.read"),
                event(3, RunEventType.STEP_STARTED, stepId = 2, tool = "termux.run", detail = "termux.run ./gradlew test"),
            ),
        )

        assertEquals("files.read notes.txt", projected.firstStepLabel)
        assertEquals("termux.run ./gradlew test", projected.latestStep?.label)
    }

    @Test
    fun aFileChangeBecomesADiffCardWithItsCounts() {
        val projected = projectRun(
            run,
            listOf(
                event(
                    1,
                    RunEventType.FILE_CHANGED,
                    detail = "notes.txt",
                    payload = """{"path":"notes.txt","diff":"--- a/notes.txt\n+++ b/notes.txt\n@@ -1,1 +1,1 @@\n-old\n+new\n","added":1,"removed":1,"truncated":false}""",
                ),
            ),
        )

        assertEquals(1, projected.diffs.size)
        assertEquals("notes.txt", projected.diffs[0].path)
        assertEquals(1, projected.diffs[0].added)
        assertEquals(1, projected.diffs[0].removed)
        assertTrue(projected.diffs[0].text.contains("+new"))
    }

    @Test
    fun anUnreadablePayloadNeverBreaksTheTimeline() {
        val projected = projectRun(
            run,
            listOf(
                event(1, RunEventType.FILE_CHANGED, detail = "notes.txt", payload = "not json"),
                event(2, RunEventType.TOOL_FAILED, stepId = 2, tool = "termux.run", detail = "exit code 1"),
            ),
        )

        assertTrue(projected.diffs.isEmpty())
        assertEquals(1, projected.failed)
        assertEquals("exit code 1", projected.steps[0].detail)
    }

    @Test
    fun theEndDetailComesFromTheMeasuredRunEvent() {
        val projected = projectRun(
            run,
            listOf(event(1, RunEventType.RUN_FAILED, detail = "the model refused the request")),
        )

        assertEquals("the model refused the request", projected.detail)
    }
}
