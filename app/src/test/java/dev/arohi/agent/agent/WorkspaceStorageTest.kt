package dev.arohi.agent.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WorkspaceStorageTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun movesProjectPluginsAndSkillsAndRemovesLegacyCopiesAfterVerification() = runBlocking {
        val files = temp.newFolder("files")
        val workspace = File(files, "workspace").apply { mkdirs() }
        File(workspace, "hello.py").writeText("print('hello')")
        File(workspace, "arohi-ui-check.txt").writeText("hello")
        val plugins = File(files, "plugins/weather").apply { mkdirs() }
        File(plugins, "plugin.json").writeText("plugin")
        val builtinPlugin = File(files, "plugins/files").apply { mkdirs() }
        File(builtinPlugin, "plugin.json").writeText("legacy builtin")
        val skillFolder = File(files, "skills/skill-builder").apply { mkdirs() }
        File(skillFolder, "SKILL.md").writeText("skill")
        val storage = storage(files)

        storage.ensureReady()

        assertEquals("print('hello')", File(storage.root, "hello.py").readText())
        assertEquals("hello", File(storage.root, "arohi-ui-check.txt").readText())
        assertEquals("plugin", File(storage.plugins, "weather/plugin.json").readText())
        assertEquals("legacy builtin", File(storage.plugins, "files/plugin.json").readText())
        assertFalse(builtinPlugin.exists())
        assertEquals("complete", File(files, "sandbox/.workspace-migrated-v1").readText().trim())
        assertEquals("skill", File(storage.skills, "skill-builder/SKILL.md").readText())
        assertFalse(workspace.exists())
        assertFalse(File(files, "plugins").exists())
        assertFalse(File(files, "skills").exists())
    }

    @Test
    fun seedsNewBuiltInSkillsIntoExistingWorkspaceWithoutOverwritingUserFiles() = runBlocking {
        val files = temp.newFolder("files")
        val storage = WorkspaceStorage(
            root = File(files, "sandbox/workspace"),
            legacyWorkspace = File(files, "workspace"),
            legacyPlugins = File(files, "plugins"),
            legacySkills = File(files, "skills"),
            migrationMarker = File(files, "sandbox/.workspace-migrated-v1"),
            builtInSkills = mapOf("new-skill" to "built-in", "custom-skill" to "default"),
            builderHashes = emptyMap(),
            builtInPlugins = mapOf("files" to "{\"name\":\"files\",\"tools\":[]}"),
        )
        storage.skills.mkdirs()
        storage.plugins.mkdirs()
        File(storage.skills, ".seeded").writeText("")
        File(storage.skills, "custom-skill").mkdirs()
        File(storage.skills, "custom-skill/SKILL.md").writeText("user edit")

        storage.ensureReady()

        assertEquals("user edit", File(storage.skills, "custom-skill/SKILL.md").readText())
        assertEquals("built-in", File(storage.skills, "new-skill/SKILL.md").readText())
        assertTrue(File(storage.skills, ".seeded").readText().contains("new-skill"))
        assertTrue(File(storage.skills, ".seeded").readText().contains("custom-skill"))
        assertEquals("{\"name\":\"files\",\"tools\":[]}", File(storage.plugins, "files/plugin.json").readText())
    }

    @Test
    fun refusesToDeleteLegacySkillWhenBuiltinUpgradeWouldChangeDestination() = runBlocking {
        val files = temp.newFolder("files")
        val legacySkill = File(files, "skills/skill-builder").apply { mkdirs() }
        File(legacySkill, "SKILL.md").writeText("legacy custom text")
        val storage = WorkspaceStorage(
            root = File(files, "sandbox/workspace"),
            legacyWorkspace = File(files, "workspace"),
            legacyPlugins = File(files, "plugins"),
            legacySkills = File(files, "skills"),
            migrationMarker = File(files, "sandbox/.workspace-migrated-v1"),
            builtInSkills = mapOf("skill-builder" to "new APK template"),
            builderHashes = mapOf("skill-builder" to "2b5f57b23518095791fdee8ff4c764688fe574f9f0250f55bc50b9c88d1df342"),
        )

        val error = try {
            storage.ensureReady()
            error("Expected post-seed verification to reject changed legacy content")
        } catch (expected: IOException) {
            expected
        }

        assertTrue(error.message.orEmpty().contains("verification failed"))
        assertEquals("legacy custom text", File(legacySkill, "SKILL.md").readText())
    }

    @Test
    fun completedOldMigrationStillMovesRemainingLegacyFiles() = runBlocking {
        val files = temp.newFolder("files")
        val legacySkills = File(files, "skills/old-skill").apply { mkdirs() }
        File(legacySkills, "SKILL.md").writeText("legacy skill")
        val storage = storage(files)
        storage.root.mkdirs()
        File(files, "sandbox/.workspace-migrated-v1").apply { parentFile?.mkdirs(); writeText("complete\n") }

        storage.ensureReady()

        assertEquals("legacy skill", File(storage.skills, "old-skill/SKILL.md").readText())
        assertFalse(File(files, "skills").exists())
    }

    @Test
    fun legacyPluginsMoveWithoutOverwritingWorkspacePluginEdits() = runBlocking {
        val files = temp.newFolder("files")
        val legacyPlugin = File(files, "plugins/weather").apply { mkdirs() }
        File(legacyPlugin, "plugin.json").writeText("legacy")
        val targetPlugin = File(files, "sandbox/workspace/plugins/weather").apply { mkdirs() }
        File(targetPlugin, "plugin.json").writeText("workspace edit")
        val storage = storage(files)
        storage.root.mkdirs()
        File(files, "sandbox/.workspace-migrated-v1").apply { parentFile?.mkdirs(); writeText("complete\n") }

        val error = try {
            storage.ensureReady()
            error("Expected conflicting plugin manifests to be preserved")
        } catch (expected: IOException) {
            expected
        }

        assertTrue(error.message.orEmpty().contains("migration conflict"))
        assertEquals("legacy", File(legacyPlugin, "plugin.json").readText())
        assertEquals("workspace edit", File(targetPlugin, "plugin.json").readText())
    }

    @Test
    fun conflictingLegacyFileFailsWithoutOverwritingEitherCopy() = runBlocking {
        val files = temp.newFolder("files")
        File(files, "workspace").apply { mkdirs() }.resolve("hello.py").writeText("old")
        val storage = storage(files)
        storage.root.mkdirs()
        File(storage.root, "hello.py").writeText("new")

        val error = try {
            storage.ensureReady()
            error("Expected migration conflict")
        } catch (expected: IOException) {
            expected
        }

        assertTrue(error.message.orEmpty().contains("migration conflict"))
        assertEquals("old", File(files, "workspace/hello.py").readText())
        assertEquals("new", File(storage.root, "hello.py").readText())
        assertTrue(File(files, "sandbox/.workspace-migrated-v1").takeIf { it.isFile }?.readText()?.trim() != "complete")
    }

    private fun storage(files: File) = WorkspaceStorage(
        root = File(files, "sandbox/workspace"),
        legacyWorkspace = File(files, "workspace"),
        legacyPlugins = File(files, "plugins"),
        legacySkills = File(files, "skills"),
        migrationMarker = File(files, "sandbox/.workspace-migrated-v1"),
        builtInSkills = mapOf("skill-builder" to "built-in"),
        builderHashes = emptyMap(),
        builtInPlugins = emptyMap(),
    )
}
