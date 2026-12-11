package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspacePathTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun relativeAndLinuxWorkspacePathsMeanTheSharedWorkspace() {
        val workspace = temp.newFolder("sandbox", "workspace")

        assertEquals(workspace.canonicalFile, resolveWorkspacePath(workspace, ""))
        assertEquals(workspace.canonicalFile, resolveWorkspacePath(workspace, "/workspace"))
        assertEquals(workspace.canonicalFile, resolveWorkspacePath(workspace, "/workspace/"))
        assertEquals(File(workspace, "notes.txt").canonicalFile, resolveWorkspacePath(workspace, "notes.txt"))
        assertEquals(
            File(workspace, "project/hello.py").canonicalFile,
            resolveWorkspacePath(workspace, "/workspace/project/hello.py"),
        )
    }

    @Test
    fun pathsCannotLeaveTheSharedWorkspace() {
        val workspace = temp.newFolder("sandbox", "workspace")

        val errors = listOf("../../etc/passwd", "/workspace/../outside").map { path ->
            try {
                resolveWorkspacePath(workspace, path)
                error("Expected '$path' to be rejected")
            } catch (expected: PluginException) {
                expected
            }
        }
        errors.forEach { assertEquals(true, it.message.orEmpty().contains("workspace")) }
    }

    @Test
    fun absolutePathsOutsideWorkspaceAreRefused() {
        val workspace = temp.newFolder("sandbox", "workspace")
        val error = try {
            resolveWorkspacePath(workspace, "/sdcard/notes.txt")
            error("Expected an Android absolute path to be refused")
        } catch (expected: PluginException) {
            expected
        }
        assertEquals(true, error.message.orEmpty().contains("/workspace"))
    }
}
