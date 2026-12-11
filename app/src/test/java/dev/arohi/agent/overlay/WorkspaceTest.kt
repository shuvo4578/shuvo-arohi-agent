package dev.arohi.agent.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTest {
    private fun Workspace.text(title: String) = open(DisplayKind.TEXT, title, "body of $title")

    @Test
    fun `a new tab comes to the front and the display is open`() {
        val workspace = Workspace()
        val first = workspace.text("one")
        val second = workspace.text("two")
        assertTrue(workspace.state.value.open)
        assertEquals(second.id, workspace.state.value.selected)
        assertEquals(listOf(first, second), workspace.state.value.tabs)
    }

    @Test
    fun `no more tabs than the limit`() {
        val workspace = Workspace()
        repeat(MAX_DISPLAY_TABS) { workspace.text("tab $it") }
        assertThrows(WorkspaceException::class.java) { workspace.text("one too many") }
    }

    @Test
    fun `replacing keeps the id and raises the version`() {
        val workspace = Workspace()
        val tab = workspace.text("old")
        val replaced = workspace.open(DisplayKind.CANVAS, "new", "<p>hi</p>", replace = tab.id)
        assertEquals(tab.id, replaced.id)
        assertEquals(tab.version + 1, replaced.version)
        assertEquals(1, workspace.state.value.tabs.size)
        assertThrows(WorkspaceException::class.java) { workspace.open(DisplayKind.TEXT, "x", "y", replace = 999) }
    }

    @Test
    fun `closed tabs come back with show again`() {
        val workspace = Workspace()
        workspace.text("one")
        workspace.text("two")
        workspace.closeAll()
        assertFalse(workspace.state.value.open)
        assertEquals(2, workspace.remembered().size)
        assertEquals(2, workspace.showAgain())
        assertEquals(listOf("one", "two"), workspace.state.value.tabs.map { it.title })
        assertEquals(0, workspace.showAgain())
    }

    @Test
    fun `kept tabs are restored only into an empty display`() {
        val kept = listOf(DisplayTab(7, DisplayKind.TEXT, "kept", "text"))
        val empty = Workspace()
        empty.restore(kept)
        assertEquals(1, empty.showAgain())
        val busy = Workspace()
        busy.text("mine")
        busy.restore(kept)
        assertEquals(0, busy.showAgain())
    }

    @Test
    fun `a report for an older load is ignored`() {
        val workspace = Workspace()
        val tab = workspace.text("one")
        workspace.report(tab.id, tab.version) { it.copy(loaded = true) }
        assertNull(workspace.reports.value[tab.id])
        workspace.beginReport(tab.id, tab.version + 1)
        workspace.report(tab.id, tab.version) { it.copy(loaded = true) }
        assertFalse(workspace.reports.value.getValue(tab.id).loaded)
        workspace.report(tab.id, tab.version + 1) { it.copy(loaded = true) }
        assertTrue(workspace.reports.value.getValue(tab.id).loaded)
    }

    @Test
    fun `a frame is kept on the screen and not too small`() {
        val frame = Frame(2f, -1f, 0.01f, 5f).fitted()
        assertTrue(frame.width >= Frame.MIN_WIDTH && frame.height >= Frame.MIN_HEIGHT)
        assertTrue(frame.x >= 0f && frame.y >= 0f)
        assertTrue(frame.x + frame.width <= 1.0001f && frame.y + frame.height <= 1.0001f)
    }

    @Test
    fun `minimizing needs an open display and opening undoes it`() {
        val workspace = Workspace()
        workspace.setMinimized(true)
        assertFalse(workspace.state.value.minimized)
        workspace.text("one")
        workspace.setMinimized(true)
        assertTrue(workspace.state.value.minimized)
        workspace.text("two")
        assertFalse(workspace.state.value.minimized)
    }

    @Test
    fun `a canvas page gets the import map for the bundled libraries`() {
        val fragment = canvasPage("<p>hello</p>")
        val full = canvasPage("<!doctype html><html><head><title>t</title></head><body>x</body></html>")
        listOf(fragment, full).forEach {
            assertTrue(it.contains("importmap"))
            assertTrue(it.contains("/lib/three.module.js"))
        }
        assertTrue(fragment.contains("<p>hello</p>"))
    }
}
