package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionRunResultTest {
    @Test
    fun noNewInputIsNotAFailureButHasNoChanges() {
        val result = ExtractionRunResult(ExtractionRunState.NO_NEW_INPUT)

        assertEquals(0, result.memoryChanges)
        assertTrue(result.succeeded)
    }

    @Test
    fun completedRunReportsItsMemoryChanges() {
        val changed = ExtractionRunResult(ExtractionRunState.COMPLETED, 2)
        val unchanged = ExtractionRunResult(ExtractionRunState.COMPLETED, 0)

        assertEquals(2, changed.memoryChanges)
        assertEquals(0, unchanged.memoryChanges)
        assertTrue(changed.succeeded)
        assertTrue(unchanged.succeeded)
    }

    @Test
    fun failedRunKeepsTheErrorForTheUser() {
        val result = ExtractionRunResult(ExtractionRunState.FAILED, error = "HTTP 500")

        assertEquals("HTTP 500", result.error)
        assertFalse(result.succeeded)
    }
}
