package dev.arohi.agent.agent

import dev.arohi.agent.data.StepCounts
import dev.arohi.agent.data.WorkerCheckpoint
import dev.arohi.agent.net.ChatReply
import dev.arohi.agent.net.ToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerLoopTest {
    private fun tool(name: String, readOnly: Boolean = false, run: suspend (JsonObject) -> JsonObject) =
        AgentTool(name = name, description = "", readOnly = readOnly, run = run)

    private fun registry(vararg tools: AgentTool) = ToolRegistry().also { it.registerAll(tools.toList()) }

    private fun calls(vararg names: String) =
        ChatReply(null, names.mapIndexed { index, name -> ToolCall("c$index", name, "{}") }, JsonArray(emptyList()), 0, 0)

    private fun answer(text: String) = ChatReply(text, emptyList(), JsonArray(emptyList()), 0, 0)

    /** A model that gives the prepared replies in order. */
    private fun script(vararg replies: ChatReply): suspend (List<JsonObject>) -> ChatReply {
        val left = ArrayDeque(replies.toList())
        return { left.removeFirst() }
    }

    @Test
    fun schemaTypesBecomeLowerCaseAtEveryDepth() {
        val schema = buildJsonObject {
            put("type", "OBJECT")
            putJsonObject("properties") { putJsonObject("name") { put("type", "STRING") } }
        }
        val converted = openAiSchema(schema)
        assertEquals("object", converted.string("type"))
        val name = (converted["properties"] as JsonObject)["name"] as JsonObject
        assertEquals(JsonPrimitive("string"), name["type"])
    }

    @Test
    fun aFinalAnswerEndsTheRunAndStepsAreCountedByMeasuredState() = runBlocking {
        val tools = registry(
            tool("read", readOnly = true) { ok() },
            tool("change") { ok() },
            tool("break") { throw ToolException("no") },
        )
        val loop = WorkerLoop(tools, setOf("read", "change", "break"), script(calls("read", "change", "break"), answer("all done")))
        val end = loop.run("task")
        assertTrue(end.finished)
        assertEquals("all done", end.text)
        assertEquals(StepCounts(passed = 1, unverified = 1, failed = 1), loop.counts)
    }

    @Test
    fun aToolOutsideTheAllowedSetIsNotRun() = runBlocking {
        var ran = false
        val tools = registry(tool("secret", readOnly = true) { ran = true; ok() })
        val loop = WorkerLoop(tools, emptySet(), script(calls("secret"), answer("done")))
        loop.run("task")
        assertFalse(ran)
        assertEquals(StepCounts(failed = 1), loop.counts)
    }

    @Test
    fun theSameFailureThreeTimesInARowEndsTheRun() = runBlocking {
        val tools = registry(tool("break") { throw ToolException("no") })
        val loop = WorkerLoop(tools, setOf("break"), script(calls("break"), calls("break"), calls("break"), answer("never asked")))
        val end = loop.run("task")
        assertFalse(end.finished)
        assertEquals(3, loop.counts.failed)
    }

    @Test
    fun anEmptyFinalAnswerIsNotAFinishedRun() = runBlocking {
        val end = WorkerLoop(registry(), emptySet(), script(answer("  "))).run("task")
        assertFalse(end.finished)
    }

    @Test
    fun aKindRulesFileIsAddedAfterTheBuiltInFacts() = runBlocking {
        var system = ""
        val loop = WorkerLoop(
            tools = registry(),
            allowed = emptySet(),
            ask = { messages ->
                system = messages.first { it.string("role") == "system" }.string("content").orEmpty()
                answer("done")
            },
        )
        loop.run("task", "# Coding worker rules\nRun the tests.")
        assertTrue(system.contains("background worker"))
        assertTrue(system.contains("Run the tests."))
        assertTrue(system.indexOf("Run the tests.") > system.indexOf("background worker"))
    }

    private fun rawCall(id: String, name: String) = buildJsonObject {
        put("id", id)
        putJsonObject("function") {
            put("name", name)
            put("arguments", "{}")
        }
    }

    private fun assistantWithCalls(vararg calls: kotlinx.serialization.json.JsonObject) = buildJsonObject {
        put("role", "assistant")
        put("content", JsonNull)
        put("tool_calls", JsonArray(calls.toList()))
    }

    @Test
    fun resumeContinuesFromTheLastSavedStepAndDoesNotRerunTheTool() = runBlocking {
        var runs = 0
        val tools = registry(tool("read", readOnly = true) { runs++; ok() })
        var saved: WorkerCheckpoint? = null
        val first = WorkerLoop(
            tools = tools,
            allowed = setOf("read"),
            ask = script(calls("read"), answer("done")),
            onCheckpoint = { saved = it },
        )
        assertTrue(first.run("task").finished)
        assertEquals(1, runs)
        assertNotNull(saved)
        assertEquals(1, saved!!.doneRounds)

        var sent: List<JsonObject> = emptyList()
        val second = WorkerLoop(
            tools = tools,
            allowed = setOf("read"),
            ask = { messages -> sent = messages; answer("done again") },
        )
        val end = second.run("task", checkpoint = saved)

        assertTrue(end.finished)
        assertEquals(1, runs)
        assertEquals(1, sent.count { it.string("role") == "tool" })
        assertEquals(StepCounts(passed = 1), second.counts)
    }

    @Test
    fun aCallThatWasRunningWhenTheAppStoppedIsNotRetried() = runBlocking {
        var ran = false
        val tools = registry(tool("change") { ran = true; ok() })
        val checkpoint = WorkerCheckpoint(
            messages = JsonArray(
                listOf(
                    chatMessage("system", "system"),
                    chatMessage("user", "task"),
                    assistantWithCalls(rawCall("c0", "change")),
                ),
            ),
            doneRounds = 0,
            inFlight = 0,
            lastFailure = "",
            sameFailures = 0,
            counts = StepCounts(),
        )
        var sent: List<JsonObject> = emptyList()
        val loop = WorkerLoop(
            tools = tools,
            allowed = setOf("change"),
            ask = { messages -> sent = messages; answer("checked") },
        )

        val end = loop.run("task", checkpoint = checkpoint)

        assertTrue(end.finished)
        assertFalse(ran)
        assertEquals(StepCounts(unverified = 1), loop.counts)
        val result = sent.first { it.string("role") == "tool" }.string("content").orEmpty()
        assertTrue(result.contains("unknown"))
    }

    @Test
    fun callsThatNeverStartedAreReportedAsNotRun() = runBlocking {
        var ran = false
        val tools = registry(tool("change") { ran = true; ok() })
        val checkpoint = WorkerCheckpoint(
            messages = JsonArray(
                listOf(
                    chatMessage("system", "system"),
                    chatMessage("user", "task"),
                    assistantWithCalls(rawCall("c0", "change"), rawCall("c1", "change")),
                    buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", "c0")
                        put("content", """{"ok":true,"state":"succeeded"}""")
                    },
                ),
            ),
            doneRounds = 0,
            inFlight = -1,
            lastFailure = "",
            sameFailures = 0,
            counts = StepCounts(passed = 1),
        )
        var sent: List<JsonObject> = emptyList()
        val loop = WorkerLoop(
            tools = tools,
            allowed = setOf("change"),
            ask = { messages -> sent = messages; answer("checked") },
        )

        val end = loop.run("task", checkpoint = checkpoint)

        assertTrue(end.finished)
        assertFalse(ran)
        assertEquals(2, sent.count { it.string("role") == "tool" })
        val notRun = sent.filter { it.string("role") == "tool" }.last().string("content").orEmpty()
        assertTrue(notRun.contains("did not run"))
        assertEquals(StepCounts(passed = 1), loop.counts)
    }

    @Test
    fun checkpointJsonKeepsMessagesAndCounts() {
        val checkpoint = WorkerCheckpoint(
            messages = JsonArray(listOf(chatMessage("system", "s"), chatMessage("user", "u"))),
            doneRounds = 2,
            inFlight = 1,
            lastFailure = "failed",
            sameFailures = 2,
            counts = StepCounts(passed = 3, unverified = 4, failed = 5),
        )

        val decoded = WorkerCheckpoint.parse(checkpoint.toJson())

        assertEquals(checkpoint, decoded)
    }

    @Test
    fun blankKindRulesAddNothingToTheBuiltInFacts() = runBlocking {
        var withEmpty = ""
        WorkerLoop(
            tools = registry(),
            allowed = emptySet(),
            ask = { messages ->
                withEmpty = messages.first { it.string("role") == "system" }.string("content").orEmpty()
                answer("done")
            },
        ).run("task", "")
        var withBlank = ""
        WorkerLoop(
            tools = registry(),
            allowed = emptySet(),
            ask = { messages ->
                withBlank = messages.first { it.string("role") == "system" }.string("content").orEmpty()
                answer("done")
            },
        ).run("task", "   \n ")
        assertEquals(withEmpty, withBlank)
        assertTrue(withEmpty.contains("background worker"))
    }
}
