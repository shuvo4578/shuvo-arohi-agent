package dev.arohi.agent.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistryExposureTest {
    @Test
    fun managerGetsBoundedEditingOwnersButNotWorkerOnlyTools() = runBlocking {
        val registry = ToolRegistry().apply {
            register(AgentTool("voice_tool", "", run = { JsonObject(emptyMap()) }))
            register(AgentTool("instruction_write", "", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            register(AgentTool("memory_add", "", owner = "memory", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            register(AgentTool("skill_write_file", "", owner = "skills", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            register(AgentTool("plugin_save", "", owner = "plugins", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            register(AgentTool("workspace_write", "", owner = "workspace", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            register(AgentTool("worker_only", "", voiceAllowed = false, run = { JsonObject(emptyMap()) }))
            register(AgentTool("task_internal", "", owner = TASK_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
            register(AgentTool("worker_start", "", owner = WORKER_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
            register(AgentTool("worker_status", "", owner = WORKER_TOOLS_OWNER, readOnly = true, run = { JsonObject(emptyMap()) }))
            register(AgentTool("worker_remove", "", owner = WORKER_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
            register(AgentTool("recovery_keep", "", owner = RECOVERY_TOOLS_OWNER, run = { JsonObject(emptyMap()) }))
        }

        val managerNames = registry.managerTools().map { it.name }.toSet()
        assertTrue("instruction_write" in managerNames)
        assertTrue("memory_add" in managerNames)
        assertTrue("skill_write_file" in managerNames)
        assertTrue("plugin_save" in managerNames)
        assertFalse("workspace_write" in managerNames)
        assertFalse("worker_only" in managerNames)
        assertFalse("task_internal" in managerNames)
        // The Manager is a primary agent too: it may delegate to workers and read their real state.
        assertTrue("worker_status" in managerNames)
        assertTrue("worker_start" in managerNames)
        assertTrue("worker_remove" in managerNames)
        assertTrue("recovery_keep" in managerNames)

        val workerNames = registry.workerTools().map { it.name }.toSet()
        assertTrue("instruction_write" in workerNames)
        assertTrue("memory_add" in workerNames)
        assertTrue("skill_write_file" in workerNames)
        assertTrue("plugin_save" in workerNames)
        assertTrue("workspace_write" in workerNames)
        assertFalse("worker_start" in workerNames)
        assertFalse("worker_status" in workerNames)
        assertFalse("task_internal" in workerNames)
    }

    @Test
    fun managerCanReadWorkerStatusAndControlWorkersButWorkersCannotControlWorkers() = runBlocking {
        val registry = ToolRegistry().apply {
            register(AgentTool("worker_status", "", owner = WORKER_TOOLS_OWNER, readOnly = true) {
                buildJsonObject { put("ok", true); put("workers", 0) }
            })
            register(AgentTool("worker_start", "", owner = WORKER_TOOLS_OWNER) {
                buildJsonObject { put("ok", true) }
            })
        }

        val status = registry.call("worker_status", JsonObject(emptyMap()))
        assertEquals(true, status.boolean("ok"))
        assertEquals("succeeded", status.string("state"))
        val started = registry.call("worker_start", JsonObject(emptyMap()))
        assertEquals(true, started.boolean("ok"))

        val workerAttempt = registry.call("worker_start", JsonObject(emptyMap()), record = false)
        assertFalse(workerAttempt.boolean("ok") == true)
        assertTrue(workerAttempt.string("error").orEmpty().contains("worker cannot start"))
    }
}
