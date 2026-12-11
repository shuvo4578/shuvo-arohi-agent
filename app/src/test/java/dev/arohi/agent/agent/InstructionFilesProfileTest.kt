package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstructionFilesProfileTest {
    @Test
    fun addsProfileWithoutChangingUserAuthoredText() {
        val result = mergeUserProfileText("# User\nKeep this note", listOf("The user's name is Alex"))

        assertTrue(result.startsWith("# User\nKeep this note"))
        assertTrue(result.startsWith("# User\nKeep this note\n\n<!-- Arohi extracted profile -->"))
        assertTrue(result.contains("<!-- Arohi extracted profile -->"))
        assertTrue(result.contains("- The user's name is Alex"))
    }

    @Test
    fun mergesDuplicateProfileFactsOnlyOnce() {
        val existing = "# User\n<!-- Arohi extracted profile -->\n## Extracted profile\n- The user's name is Alex"
        val result = mergeUserProfileText(existing, listOf("The user's name is Alex", "User lives in Dhaka"))

        assertEquals(1, Regex("- The user's name is Alex").findAll(result).count())
        assertTrue(result.contains("- User lives in Dhaka"))
    }
}
