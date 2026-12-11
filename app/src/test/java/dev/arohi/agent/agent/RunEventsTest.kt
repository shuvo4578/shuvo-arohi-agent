package dev.arohi.agent.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunEventsTest {
    private class MemoryStore : RunEventStore {
        val runs = LinkedHashMap<String, RunRecord>()
        val events = ArrayList<RunEvent>()

        override suspend fun ensureRun(run: RunRecord) {
            runs.putIfAbsent(run.id, run)
        }

        override suspend fun updateRun(runId: String, state: RunState, updated: Long) {
            val old = runs[runId] ?: return
            runs[runId] = RunRecord(old.id, old.kind, old.title, state, old.created, updated)
        }

        override suspend fun maxSeq(runId: String): Long = events.filter { it.runId == runId }.maxOfOrNull { it.seq } ?: 0

        override suspend fun maxStepId(runId: String): Long =
            events.filter { it.runId == runId }.mapNotNull { it.stepId }.maxOrNull() ?: 0

        override suspend fun add(event: RunEvent) {
            if (events.none { it.runId == event.runId && it.seq == event.seq }) events += event
        }

        override suspend fun trim(runId: String, keep: Int) {
            val own = events.filter { it.runId == runId }.sortedBy { it.seq }
            val remove = own.dropLast(keep).map { it.seq }.toSet()
            events.removeAll { it.runId == runId && it.seq in remove }
        }

        override suspend fun trimRuns(keep: Int) {
            val drop = runs.values.sortedByDescending { it.updated }.drop(keep).map { it.id }.toSet()
            drop.forEach { runs.remove(it) }
            events.removeAll { it.runId in drop }
        }

        override suspend fun events(runId: String): List<RunEvent> =
            events.filter { it.runId == runId }.sortedBy { it.seq }

        override suspend fun recentRuns(limit: Int): List<RunRecord> =
            runs.values.sortedByDescending { it.updated }.take(limit)

        override suspend fun recoveryCandidates(): List<RunRecord> =
            runs.values.filter { it.state == RunState.RUNNING || it.state == RunState.FAILED || it.state == RunState.WAITING }

        override suspend fun markStaleRunsWaiting() {
            runs.replaceAll { _, run ->
                if (run.state == RunState.RUNNING) RunRecord(run.id, run.kind, run.title, RunState.WAITING, run.created, run.updated)
                else run
            }
        }

        override suspend fun run(runId: String): RunRecord? = runs[runId]
    }

    @Test
    fun staleRunningRunsBecomeWaitingAndAreRecoveryCandidates() = runBlocking {
        val store = MemoryStore()
        store.ensureRun(RunRecord("stale", RunKind.MANAGER, "pending", RunState.RUNNING, 1L, 2L))
        store.ensureRun(RunRecord("done", RunKind.MANAGER, "done", RunState.COMPLETED, 1L, 2L))

        store.markStaleRunsWaiting()

        assertEquals(RunState.WAITING, store.run("stale")?.state)
        assertEquals(listOf("stale"), store.recoveryCandidates().map { it.id })
    }

    @Test
    fun startAndFinishWriteMeasuredRunState() = runBlocking {
        val store = MemoryStore()
        val recorder = RunEventRecorder(store, clock = { 100L })
        val run = recorder.start(RunKind.MANAGER, "question")

        assertEquals(listOf(RunEventType.RUN_STARTED), store.events.map { it.type })
        run.finish(RunState.COMPLETED, "answered")

        assertEquals(RunState.COMPLETED, store.runs.getValue(run.id).state)
        assertEquals(RunEventType.RUN_COMPLETED, store.events.last().type)
        assertEquals(2, store.events.map { it.seq }.distinct().size)
    }

    @Test
    fun stepStartedAndToolEndedShareTheStepId() = runBlocking {
        val store = MemoryStore()
        val run = RunEventRecorder(store, clock = { 1L }).start(RunKind.WORKER, "task")

        val step = run.startStep("files.write", "files.write notes.txt")
        run.endStep(step, "files.write", StepState.SUCCEEDED, "read the file back", "{\"bytes\":4}")

        val started = store.events.first { it.type == RunEventType.STEP_STARTED }
        val ended = store.events.first { it.type == RunEventType.TOOL_SUCCEEDED }
        assertEquals(step, started.stepId)
        assertEquals(step, ended.stepId)
        assertEquals("files.write", ended.tool)
        assertEquals(StepState.SUCCEEDED.label, ended.state)
        assertEquals("read the file back", ended.detail)
    }

    @Test
    fun failureAndUnverifiedHaveTheirOwnEventTypes() = runBlocking {
        val store = MemoryStore()
        val run = RunEventRecorder(store, clock = { 1L }).start(RunKind.MANAGER, "task")
        val failed = run.startStep("termux.run", "termux.run")
        run.endStep(failed, "termux.run", StepState.FAILED, "exit code 1", null)
        val unverified = run.startStep("sandbox.run", "sandbox.run")
        run.endStep(unverified, "sandbox.run", StepState.UNVERIFIED, "exit code 0", "{\"output\":\"ok\"}")

        assertTrue(store.events.any { it.type == RunEventType.TOOL_FAILED })
        assertTrue(store.events.any { it.type == RunEventType.TOOL_UNVERIFIED })
    }

    @Test
    fun aRefusedCallIsStillAMeasuredFailedStep() = runBlocking {
        val store = MemoryStore()
        val run = RunEventRecorder(store, clock = { 1L }).start(RunKind.MANAGER, "task")

        run.refusedStep("missing", "Unknown tool 'missing'")

        val started = store.events.filter { it.type == RunEventType.STEP_STARTED }
        val failed = store.events.filter { it.type == RunEventType.TOOL_FAILED }
        assertEquals(1, started.size)
        assertEquals(1, failed.size)
        assertEquals(started.first().stepId, failed.first().stepId)
    }

    @Test
    fun eventsAreCappedAndNewestSurvive() = runBlocking {
        val store = MemoryStore()
        val run = RunEventRecorder(store, clock = { 1L }).start(RunKind.VOICE, "voice")
        repeat(MAX_EVENTS_PER_RUN + 20) { run.note(RunEventType.OUTPUT, detail = "tick $it") }

        val stored = store.events(run.id)
        assertEquals(MAX_EVENTS_PER_RUN, stored.size)
        assertEquals(RunEventType.OUTPUT, stored.last().type)
        assertEquals(MAX_EVENTS_PER_RUN + 21L, stored.last().seq)
    }

    @Test
    fun resumedRunKeepsItsOldEventsAndSequence() = runBlocking {
        val store = MemoryStore()
        val recorder = RunEventRecorder(store, clock = { 1L })
        val first = recorder.start(RunKind.WORKER, "task", runId = "worker:abc")
        first.note(RunEventType.OUTPUT, detail = "half way")

        val second = recorder.resume(RunKind.WORKER, "worker:abc", "task")
        second.note(RunEventType.OUTPUT, detail = "continuing")

        val events = store.events("worker:abc")
        assertTrue(events.any { it.type == RunEventType.WORKER_RESUMED })
        assertEquals(events.map { it.seq }.sorted(), events.map { it.seq })
        assertEquals(events.size, events.map { it.seq }.distinct().size)
    }

    @Test
    fun payloadKeepsOnlyMeasuredFieldsAndDropsPrivateText() {
        val payload = measuredPayload(
            buildJsonObject {
                put("ok", true)
                put("text", "private file contents")
                put("output", "line one\nline two")
                put("exit_code", 0)
                put("evidence", "read back")
            },
        ).orEmpty()

        assertTrue("line one" in payload)
        assertTrue("exit_code" in payload)
        assertFalse("private file contents" in payload)
        assertFalse("ok" in payload)
    }

    @Test
    fun payloadIsBounded() {
        val payload = measuredPayload(
            buildJsonObject { put("output", "x".repeat(MAX_EVENT_PAYLOAD_CHARS * 2)) },
        )
        assertEquals(MAX_EVENT_PAYLOAD_CHARS, payload?.length)
    }

    @Test
    fun storageErrorDoesNotStopExecution() = runBlocking {
        val errors = ArrayList<Throwable>()
        val broken = object : RunEventStore by MemoryStore() {
            override suspend fun add(event: RunEvent) = throw IllegalStateException("disk full")
        }
        val run = RunEventRecorder(broken, clock = { 1L }, onError = { errors += it }).start(RunKind.MANAGER, "task")
        run.note(RunEventType.OUTPUT, detail = "still working")

        // RUN_STARTED and the note both failed to persist, and both were reported.
        assertEquals(2, errors.size)
    }

    @Test
    fun toolRegistryWritesStartAndResultForEachCall() = runBlocking {
        val store = MemoryStore()
        val recorder = RunEventRecorder(store, clock = { 1L })
        val run = recorder.start(RunKind.MANAGER, "task")
        val registry = ToolRegistry().also {
            it.register(AgentTool("read_one", "", readOnly = true, run = {
                buildJsonObject {
                    put("ok", true)
                    put("value", "proof")
                }
            }))
        }

        registry.call("read_one", JsonObject(emptyMap()), run = run)

        assertEquals(
            listOf(RunEventType.RUN_STARTED, RunEventType.STEP_STARTED, RunEventType.TOOL_SUCCEEDED),
            store.events(run.id).map { it.type },
        )
    }

    @Test
    fun toolRegistryMarksAThrownToolFailedAndStopsTheStep() = runBlocking {
        val store = MemoryStore()
        val recorder = RunEventRecorder(store, clock = { 1L })
        val run = recorder.start(RunKind.MANAGER, "task")
        val registry = ToolRegistry().also {
            it.register(AgentTool("broken", "", run = { throw ToolException("no disk") }))
        }

        val result = registry.call("broken", JsonObject(emptyMap()), run = run)

        assertEquals("failed", result["state"]?.toString()?.trim('"'))
        assertEquals(
            listOf(RunEventType.RUN_STARTED, RunEventType.STEP_STARTED, RunEventType.TOOL_FAILED),
            store.events(run.id).map { it.type },
        )
    }

    @Test
    fun toolRegistryDoesNotWriteARunWhenNoneIsOpen() = runBlocking {
        val registry = ToolRegistry().also {
            it.register(AgentTool("read_one", "", readOnly = true, run = { buildJsonObject { put("ok", true) } }))
        }
        val result = registry.call("read_one", JsonObject(emptyMap()))
        assertEquals("succeeded", result["state"]?.toString()?.trim('"'))
    }

}
