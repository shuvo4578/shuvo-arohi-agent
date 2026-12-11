package dev.arohi.agent.agent

import dev.arohi.agent.data.StepCounts
import dev.arohi.agent.data.Worker
import dev.arohi.agent.data.WorkerKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingWorkTest {
    private fun worker(
        id: String,
        status: String = Worker.INTERRUPTED,
        checkpoint: String = "",
        result: String = "",
        passed: Int = 0,
        unverified: Int = 0,
        failed: Int = 0,
    ) = Worker(
        id = id,
        name = "Worker $id",
        prompt = "Task",
        status = status,
        result = result,
        activity = "read_file",
        counts = StepCounts(passed, unverified, failed),
        created = 1L,
        finished = null,
        kind = WorkerKind.GENERAL,
        checkpoint = checkpoint,
    )

    private fun run(state: RunState, kind: RunKind = RunKind.MANAGER) =
        RunRecord("run-$state", kind, "A measured task", state, created = 1L, updated = 2L)

    @Test
    fun interruptedWorkerWithCheckpointIsReportedAsContinuable() {
        val text = PendingWork(workers = listOf(worker("w1", checkpoint = "{\"step\":3}"))).event()

        assertTrue(text.contains("Worker w1"))
        assertTrue(text.contains("id w1"))
        assertTrue(text.contains("stopped before it finished"))
        assertTrue(text.contains("saved checkpoint"))
    }

    @Test
    fun interruptedWorkerWithoutCheckpointCannotClaimContinuation() {
        val text = PendingWork(workers = listOf(worker("w2"))).event()

        assertTrue(text.contains("no saved checkpoint"))
        assertTrue(text.contains("cannot continue"))
    }

    @Test
    fun failedWorkerKeepsMeasuredCountsAndAppReason() {
        val text = PendingWork(
            workers = listOf(
                worker("w3", status = Worker.FAILED, result = "app stopped", passed = 2, unverified = 1, failed = 1),
            ),
        ).event()

        assertTrue(text.contains("failed"))
        assertTrue(text.contains("proven done 2"))
        assertTrue(text.contains("not proven 1"))
        assertTrue(text.contains("failed 1"))
        assertTrue(text.contains("app stopped"))
    }

    @Test
    fun interruptedRunIsReportedWithoutInventingResumeSupport() {
        val events = listOf(
            RunEvent("run-1", 1, 1L, RunEventType.STEP_STARTED, stepId = 1, tool = "files", detail = "write_file"),
            RunEvent("run-1", 2, 2L, RunEventType.TOOL_FAILED, stepId = 1, tool = "files", state = "failed", detail = "No permission"),
        )
        val text = PendingWork(runs = listOf(run(RunState.FAILED) to events)).event()

        assertTrue(text.contains("manager run"))
        assertTrue(text.contains("failed"))
        assertTrue(text.contains("no saved checkpoint"))
        assertTrue(text.contains("failure: No permission"))
    }

    @Test
    fun eventAsksTheModelToChooseWordsInsteadOfScriptingOne() {
        val text = PendingWork(workers = listOf(worker("w4", checkpoint = "x"))).event()

        assertTrue(text.contains("your own words"))
        assertTrue(text.contains("worker_resume"))
        assertTrue(text.contains("worker_remove"))
        assertFalse("The app must not script the user-facing question in Bengali", text.contains("বলুন"))
        assertFalse(text.contains("হ্যাঁ"))
    }

    @Test
    fun emptyWorkProducesNoEvent() {
        assertTrue(PendingWork().isEmpty)
    }
}
