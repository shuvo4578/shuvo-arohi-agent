package dev.arohi.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShellOutputTest {
    @Test
    fun exitCodeIsSplitFromTheOutput() {
        val result = parseShellOutput("line one\r\nline two\r\n__arohi_exit:0\r\n", timedOut = false, truncated = false)
        assertEquals("line one\nline two", result.output)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun failingCommandKeepsItsCode() {
        val result = parseShellOutput("Exception: no such permission\n__arohi_exit:255\n", timedOut = false, truncated = false)
        assertEquals("Exception: no such permission", result.output)
        assertEquals(255, result.exitCode)
    }

    @Test
    fun missingMarkMeansTheCodeIsUnknown() {
        val result = parseShellOutput("half an out", timedOut = true, truncated = false)
        assertEquals("half an out", result.output)
        assertNull(result.exitCode)
    }

    @Test
    fun onlyTheLastMarkCounts() {
        val result = parseShellOutput("__arohi_exit:7\n__arohi_exit:0\n", timedOut = false, truncated = false)
        assertEquals("__arohi_exit:7", result.output)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun brokenMarkLeavesTheOutputWhole() {
        val result = parseShellOutput("data __arohi_exit:", timedOut = false, truncated = true)
        assertEquals("data __arohi_exit:", result.output)
        assertNull(result.exitCode)
    }

    @Test
    fun theMarkGoesOnItsOwnLine() {
        assertEquals("ls -l\necho __arohi_exit:\$?", withExitMark("ls -l"))
    }
}
