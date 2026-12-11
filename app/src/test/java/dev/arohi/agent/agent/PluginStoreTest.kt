package dev.arohi.agent.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun acceptsPythonScriptsInsidePluginFolderAndRejectsEscapingPaths() {
        val store = PluginStore(storage(), emptyList())
        val valid = """{"name":"sample","tools":[{"name":"run","run":{"type":"python","command":"scripts/run.py"}}]}"""
        val invalid = """{"name":"sample","tools":[{"name":"run","run":{"type":"python","command":"../outside.py"}}]}"""

        assertEquals("scripts/run.py", store.parse(valid).tools.single().run.command)
        val error = try {
            store.parse(invalid)
            error("Expected an escaping script path to be rejected")
        } catch (expected: PluginException) {
            expected
        }
        assertTrue(error.message.orEmpty().contains("inside its plugin folder"))
    }

    @Test
    fun rejectsInvalidPythonEnvironmentVariableNames() {
        val store = PluginStore(storage(), emptyList())
        val manifest = """{"name":"sample","tools":[{"name":"run","run":{"type":"python","command":"run.py","environment":{"BAD-NAME":"value"}}}]}"""

        val error = try {
            store.parse(manifest)
            error("Expected invalid environment variable name to be rejected")
        } catch (expected: PluginException) {
            expected
        }
        assertTrue(error.message.orEmpty().contains("invalid or reserved environment variable"))
    }

    @Test
    fun rejectsPythonEnvironmentThatWouldReplaceSandboxRuntimeVariables() {
        val store = PluginStore(storage(), emptyList())
        val manifest = """{"name":"sample","tools":[{"name":"run","run":{"type":"python","command":"run.py","environment":{"LD_LIBRARY_PATH":"override"}}}]}"""

        val error = try {
            store.parse(manifest)
            error("Expected reserved sandbox variable to be rejected")
        } catch (expected: PluginException) {
            expected
        }
        assertTrue(error.message.orEmpty().contains("reserved environment variable"))
    }

    @Test
    fun workspaceSeededBuiltInManifestDefinesPluginTools() = runBlocking {
        val manifest = """{"name":"device","description":"Phone facts","tools":[{"name":"info","run":{"type":"builtin"}}]}"""
        val storage = storage(mapOf("device" to manifest))
        storage.plugins.mkdirs()
        File(storage.plugins, "device/plugin.json").apply { parentFile?.mkdirs(); writeText(manifest) }
        val store = PluginStore(storage)

        assertEquals("device", store.list().first().name)
        assertEquals("info", store.list().first().manifest.tools.single().name)
    }

    @Test
    fun pluginsScreenInventoryContainsBuiltInAndWorkspacePlugins() = runBlocking {
        val builtInManifest = """{"name":"device","description":"Phone facts","tools":[{"name":"info","run":{"type":"builtin"}}]}"""
        val storage = storage(mapOf("device" to builtInManifest))
        storage.plugins.mkdirs()
        File(storage.plugins, "device/plugin.json").apply { parentFile?.mkdirs(); writeText(builtInManifest) }
        val store = PluginStore(storage)
        store.save(PluginManifest("weather", "Forecast", tools = listOf(tool("forecast"))))

        val screenPlugins = store.workspacePlugins()
        val agentPlugins = store.list()

        assertEquals(listOf("device", "weather"), screenPlugins.map { it.name })
        assertTrue(screenPlugins.first().builtIn)
        assertFalse(screenPlugins.last().builtIn)
        assertEquals(listOf("device", "weather"), agentPlugins.map { it.name })
    }

    private fun storage(builtInPlugins: Map<String, String> = emptyMap()): WorkspaceStorage {
        val files = temp.newFolder("files")
        return WorkspaceStorage(
            root = File(files, "sandbox/workspace"),
            legacyWorkspace = File(files, "workspace"),
            legacyPlugins = File(files, "plugins"),
            legacySkills = File(files, "skills"),
            migrationMarker = File(files, "sandbox/.workspace-migrated-v1"),
            builtInSkills = emptyMap(),
            builderHashes = emptyMap(),
            builtInPlugins = builtInPlugins,
        )
    }

    private fun tool(name: String) = PluginToolSpec(
        name = name,
        description = name,
        run = PluginAction(PluginAction.BUILT_IN),
    )
}
