package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LineDiffTest {
    @Test
    fun identicalTextHasNoDiff() {
        assertNull(lineDiff("a.txt", "same\n", "same\n"))
    }

    @Test
    fun aChangedLineIsRemovedThenAdded() {
        val diff = lineDiff("notes.txt", "one\ntwo\nthree\n", "one\nchanged\nthree\n")
        assertNotNull(diff)
        assertEquals(1, diff!!.added)
        assertEquals(1, diff.removed)
        assertTrue(diff.text.contains("-two"))
        assertTrue(diff.text.contains("+changed"))
        assertTrue(diff.text.contains("--- a/notes.txt"))
        assertTrue(diff.text.contains("+++ b/notes.txt"))
        assertTrue(diff.text.contains(" one"))
        assertTrue(diff.text.contains(" three"))
    }

    @Test
    fun aNewFileIsAllAddedAndADeletedFileIsAllRemoved() {
        val created = lineDiff("new.txt", "", "a\nb")
        assertEquals(2, created!!.added)
        assertEquals(0, created.removed)
        assertTrue(created.text.contains("+a"))

        val deleted = lineDiff("old.txt", "a\nb", "")
        assertEquals(0, deleted!!.added)
        assertEquals(2, deleted.removed)
        assertTrue(deleted.text.contains("-a"))
        assertTrue(deleted.text.contains("-b"))
    }

    @Test
    fun windowsLineEndingsDoNotCountAsAChange() {
        assertNull(lineDiff("a.txt", "one\r\ntwo\r\n", "one\ntwo\n"))
    }

    @Test
    fun aFinalNewlineAloneIsNotAnAddedLine() {
        assertNull(lineDiff("a.txt", "one\ntwo", "one\ntwo\n"))
    }

    @Test
    fun aHugeDiffIsCutButTheCountsStayComplete() {
        val before = (1..500).joinToString("\n") { "old $it" }
        val after = (1..500).joinToString("\n") { "new $it" }
        val diff = lineDiff("big.txt", before, after, maxChars = 300)
        assertNotNull(diff)
        assertTrue(diff!!.truncated)
        assertTrue(diff.text.length <= 320)
        assertEquals(500, diff.added)
        assertEquals(500, diff.removed)
    }

    @Test
    fun projectionKeepsMeasuredStepAndDiffFacts() {
        val run = RunRecord("r1", RunKind.MANAGER, "edit a file", RunState.COMPLETED, 10, 20)
        val events = listOf(
            RunEvent("r1", 1, 10, RunEventType.RUN_STARTED, detail = "edit a file"),
            RunEvent("r1", 2, 11, RunEventType.STEP_STARTED, stepId = 1, tool = "files.write", detail = "files.write notes.txt"),
            RunEvent(
                "r1", 3, 12, RunEventType.TOOL_SUCCEEDED, stepId = 1, tool = "files.write",
                state = "succeeded",
                payload = """{"path":"notes.txt","change":"modified","added":1,"removed":1,"diff":"@@ -1 +1 @@\n-old\n+new"}""",
            ),
            RunEvent(
                "r1", 4, 13, RunEventType.FILE_CHANGED, stepId = 1, tool = "files.write", detail = "notes.txt",
                payload = """{"path":"notes.txt","diff":"@@ -1 +1 @@\n-old\n+new","added":1,"removed":1,"truncated":false}""",
            ),
            RunEvent("r1", 5, 14, RunEventType.RUN_COMPLETED, detail = "answered"),
        )

        val projected = projectRun(run, events)

        assertEquals(1, projected.passed)
        assertEquals(1, projected.steps.size)
        assertEquals("files.write notes.txt", projected.steps.single().label)
        assertEquals(StepState.SUCCEEDED, projected.steps.single().state)
        assertEquals(1, projected.diffs.size)
        assertEquals("notes.txt", projected.diffs.single().path)
        assertEquals(1, projected.diffs.single().added)
        assertTrue(projected.diffs.single().text.contains("+new"))
    }
}
