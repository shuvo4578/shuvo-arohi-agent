package dev.arohi.agent.agent

import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.Endpoint
import dev.arohi.agent.net.ChatReply
import dev.arohi.agent.net.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagerCoreTest {
    private fun manager(
        scope: CoroutineScope,
        request: suspend (List<JsonObject>, List<JsonObject>) -> ChatReply,
        toolRegistry: ToolRegistry = ToolRegistry(),
        settings: AppSettings = AppSettings(worker = Endpoint("https://example.test/v1", "text-model", "worker")),
        instructions: String = "TEST MANAGER PROMPT",
        chat: ManagerChat = object : ManagerChat {
            override fun addUserText(text: String) = 42L
            override fun addAgentText(text: String) = Unit
            override fun addNote(text: String) = Unit
            override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
            override suspend fun rewindTo(messageId: Long) = true
        },
    ) = ManagerCore(
        loadSettings = { settings },
        loadKey = { "test-key" },
        loadInstructions = { instructions },
        requestChat = { _, _, _, messages, declarations -> request(messages, declarations) },
        chat = chat,
        tools = toolRegistry,
        scope = scope,
    )

    @Test
    fun managerUsesTextChatToolsAndReturnsTextOnly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val messages = mutableListOf<String>()
            val replies = mutableListOf<String>()
            var sentMessages: List<JsonObject> = emptyList()
            var declaredTools: List<JsonObject> = emptyList()
            val manager = manager(
                scope = scope,
                request = { requestMessages, declarations ->
                    sentMessages = requestMessages
                    declaredTools = declarations
                    ChatReply("A text reply", emptyList(), JsonArray(emptyList()), 3, 2)
                },
                chat = object : ManagerChat {
                    override fun addUserText(text: String): Long { messages += "user:$text"; return 7L }
                    override fun addAgentText(text: String) { replies += text; messages += "agent:$text" }
                    override fun addNote(text: String) { messages += "note:$text" }
                    override fun history(maxChars: Int, beforeId: Long): List<Pair<Boolean, String>> {
                        assertEquals(7L, beforeId)
                        return listOf(true to "আগের প্রশ্ন", false to "আগের উত্তর")
                    }
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("  নতুন প্রশ্ন  ")
            yield()

            assertEquals(listOf("user:নতুন প্রশ্ন", "agent:A text reply"), messages)
            assertEquals(listOf("A text reply"), replies)
            assertEquals("system", sentMessages.first()["role"]?.toString()?.trim('"'))
            assertEquals("TEST MANAGER PROMPT", sentMessages.first()["content"]?.toString()?.trim('"'))
            assertEquals("user", sentMessages.last()["role"]?.toString()?.trim('"'))
            assertTrue(declaredTools.isEmpty())
            assertFalse(manager.busy.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun managerCanDelegateToWorkersAndReadTheirMeasuredState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val registry = ToolRegistry().also {
                it.register(AgentTool("voice_tool", "", run = { JsonObject(emptyMap()) }))
                it.register(AgentTool("worker_only", "", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            }
            registry.register(AgentTool("worker_owner", "", owner = WORKER_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
            registry.register(AgentTool("worker_status", "", owner = WORKER_TOOLS_OWNER, readOnly = true, run = { JsonObject(emptyMap()) }))
            registry.register(AgentTool("task_owner", "", owner = TASK_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
            var declared: List<JsonObject> = emptyList()
            val manager = manager(
                scope = scope,
                request = { _, tools ->
                    declared = tools
                    ChatReply("ok", emptyList(), JsonArray(emptyList()), 0, 0)
                },
                toolRegistry = registry,
                chat = object : ManagerChat {
                    override fun addUserText(text: String) = 42L
                    override fun addAgentText(text: String) = Unit
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("hello")
            yield()

            val declarationText = declared.toString()
            assertEquals(3, declared.size)
            assertTrue("voice_tool" in declarationText)
            assertTrue("worker_status" in declarationText)
            assertTrue("worker_owner" in declarationText)
            assertFalse("worker_only" in declarationText)
            assertFalse("task_owner" in declarationText)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun managerToolCallsUseRegisteredToolAndSendMeasuredResultBack() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var runs = 0
            val registry = ToolRegistry().also {
                it.register(AgentTool("safe_read", "", readOnly = true, run = {
                    runs++
                    buildJsonObject { put("value", "checked") }
                }))
            }
            var secondRequest: List<JsonObject> = emptyList()
            var round = 0
            val manager = manager(
                scope = scope,
                request = { messages, _ ->
                    round++
                    if (round == 1) {
                        ChatReply(null, listOf(ToolCall("call-1", "safe_read", "{}")), JsonArray(listOf(buildJsonObject {
                            put("id", "call-1")
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", "safe_read")
                                put("arguments", "{}")
                            })
                        })), 0, 0)
                    } else {
                        secondRequest = messages
                        ChatReply("verified reply", emptyList(), JsonArray(emptyList()), 0, 0)
                    }
                },
                toolRegistry = registry,
                chat = object : ManagerChat {
                    override fun addUserText(text: String) = 42L
                    override fun addAgentText(text: String) = Unit
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("read")
            yield()

            assertEquals(1, runs)
            assertTrue(secondRequest.any { it["role"]?.toString()?.trim('"') == "tool" && "checked" in it.toString() })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun workerCannotCallWorkerManagementOrThePrimaryAgentLedger() = runBlocking {
        val registry = ToolRegistry().also {
            it.register(AgentTool("worker_start", "", owner = WORKER_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
            it.register(AgentTool("task_start", "", owner = TASK_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
        }

        val startResult = registry.call("worker_start", JsonObject(emptyMap()), record = false)
        val taskResult = registry.call("task_start", JsonObject(emptyMap()), record = false)

        assertEquals(false, startResult["ok"]?.toString()?.toBoolean())
        assertEquals(false, taskResult["ok"]?.toString()?.toBoolean())
    }

    @Test
    fun stopPreventsAnInFlightResponseFromBeingAddedToChat() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val pending = kotlinx.coroutines.CompletableDeferred<ChatReply>()
            val replies = mutableListOf<String>()
            val manager = manager(
                scope = scope,
                request = { _, _ -> pending.await() },
                chat = object : ManagerChat {
                    override fun addUserText(text: String) = 42L
                    override fun addAgentText(text: String) { replies += text }
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("question")
            assertTrue(manager.busy.value)
            manager.stop()
            pending.complete(ChatReply("late reply", emptyList(), JsonArray(emptyList()), 0, 0))
            yield()

            assertTrue(replies.isEmpty())
            assertFalse(manager.busy.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun inputSentWhileBusyIsKeptAndRunsAfterTheCurrentTurn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val users = mutableListOf<String>()
            val answers = mutableListOf<String>()
            var calls = 0
            val manager = manager(
                scope = scope,
                request = { _, _ ->
                    calls++
                    if (calls == 1) gate.await()
                    ChatReply("answer $calls", emptyList(), JsonArray(emptyList()), 0, 0)
                },
                chat = object : ManagerChat {
                    override fun addUserText(text: String): Long {
                        users += text
                        return 100L + users.size
                    }
                    override fun addAgentText(text: String) { answers += text }
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("first")
            assertTrue(manager.busy.value)
            manager.sendText("second")

            // The busy turn must not lose the second input.
            assertEquals(listOf("first", "second"), users)

            gate.complete(Unit)
            repeat(50) { if (manager.busy.value) yield() }

            assertEquals(listOf("answer 1", "answer 2"), answers)
            assertFalse(manager.busy.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rewindCancelsTheTurnAndSendsTheEditedTextAfterTruncation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val order = mutableListOf<String>()
            val manager = manager(
                scope = scope,
                request = { _, _ -> ChatReply("ok", emptyList(), JsonArray(emptyList()), 0, 0) },
                chat = object : ManagerChat {
                    override fun addUserText(text: String): Long {
                        order += "user:$text"
                        return 200L + order.size
                    }
                    override fun addAgentText(text: String) { order += "agent:$text" }
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long): Boolean {
                        order += "rewind:$messageId"
                        return true
                    }
                },
            )

            manager.rewindAndSend(5L, "edited")
            repeat(50) { if (manager.busy.value) yield() }

            assertEquals(listOf("rewind:5", "user:edited", "agent:ok"), order)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun promptsQueuedBeforeTheRewoundMessageRunAheadOfTheEditedText() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val requests = mutableListOf<String>()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            var first = true
            var nextId = 1L
            val manager = manager(
                scope = scope,
                request = { messages, _ ->
                    val prompt = messages.last()["content"]?.toString()?.trim('"').orEmpty()
                    requests += prompt
                    if (first) {
                        first = false
                        gate.await()
                    }
                    ChatReply("ok", emptyList(), JsonArray(emptyList()), 0, 0)
                },
                chat = object : ManagerChat {
                    override fun addUserText(text: String): Long = nextId++
                    override fun addAgentText(text: String) = Unit
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("running")
            manager.sendText("queued")
            // The selected message (id 3) comes after the queued prompt (id 2).
            manager.rewindAndSend(3L, "edited")
            gate.complete(Unit)
            repeat(100) { if (manager.busy.value) yield() }

            assertEquals(listOf("running", "queued", "edited"), requests)
            assertFalse(manager.busy.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aTransientModelFailureIsRetriedAndTheAnswerIsShownOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var calls = 0
            val replies = mutableListOf<String>()
            val manager = manager(
                scope = scope,
                request = { _, _ ->
                    calls++
                    if (calls == 1) throw java.io.IOException("network down")
                    ChatReply("recovered", emptyList(), JsonArray(emptyList()), 0, 0)
                },
                chat = object : ManagerChat {
                    override fun addUserText(text: String) = 42L
                    override fun addAgentText(text: String) { replies += text }
                    override fun addNote(text: String) = Unit
                    override fun history(maxChars: Int, beforeId: Long) = emptyList<Pair<Boolean, String>>()
                    override suspend fun rewindTo(messageId: Long) = true
                },
            )

            manager.sendText("hello")
            kotlinx.coroutines.withTimeout(10_000) { manager.busy.first { !it } }

            assertEquals(2, calls)
            assertEquals(listOf("recovered"), replies)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun managerFallsBackToBuiltInRulesWhenInstructionTextIsEmpty() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var systemText = ""
            val manager = manager(
                scope = scope,
                request = { requestMessages, _ ->
                    systemText = requestMessages.first()["content"]?.toString()?.trim('"').orEmpty()
                    ChatReply("ok", emptyList(), JsonArray(emptyList()), 0, 0)
                },
                instructions = "   ",
            )

            manager.sendText("hello")
            yield()

            assertTrue(systemText.contains("Arohi Manager"))
        } finally {
            scope.cancel()
        }
    }
}
