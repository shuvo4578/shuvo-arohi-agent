package dev.arohi.agent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserProfilePolicyTest {
    @Test
    fun onlyExplicitSelfProfileFactsEnterTheProfile() {
        assertTrue(isUserProfileFact("preference", "user_said", true, "User likes roses."))
        assertTrue(isUserProfileFact("fact", "user_said", true, "My name is Alex"))
        assertFalse(isUserProfileFact("fact", "conversation", true, "User lives in Dhaka"))
        assertFalse(isUserProfileFact("episode", "user_said", true, "User visited Dhaka"))
        assertFalse(isUserProfileFact("fact", "user_said", false, "User likes roses."))
        assertFalse(isUserProfileFact("fact", "user_said", true, "The user's friend likes roses."))
        assertFalse(isUserProfileFact("fact", "user_said", true, "Dhaka is the capital of Bangladesh."))
    }

    @Test
    fun directMemoryAddRequiresProfileTagAndSelfFocusedText() {
        assertTrue(isDirectUserProfileFact(listOf("preference"), "I like roses"))
        assertTrue(isDirectUserProfileFact(listOf("personal"), "My name is Alex"))
        assertFalse(isDirectUserProfileFact(listOf("preference"), "My friend likes roses"))
        assertFalse(isDirectUserProfileFact(listOf("family"), "I like roses"))
        assertFalse(isDirectUserProfileFact(listOf("preference"), "Roses are flowers"))
    }
}
