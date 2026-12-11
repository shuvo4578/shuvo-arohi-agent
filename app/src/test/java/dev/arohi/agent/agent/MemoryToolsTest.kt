package dev.arohi.agent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolsTest {
    @Test
    fun syncsProfileForExplicitIdentityTagsOnly() {
        assertTrue(shouldSyncUserProfile(listOf("identity"), "My name is Alex"))
        assertTrue(shouldSyncUserProfile(listOf("name"), "My name is Alex"))
        assertTrue(shouldSyncUserProfile(listOf(" USER_NAME "), "My name is Alex"))
        assertTrue(shouldSyncUserProfile(listOf("name"), "User's name is Alex"))
        assertTrue(shouldSyncUserProfile(listOf("name"), "The user's name is Alex"))
        assertFalse(shouldSyncUserProfile(listOf("name"), "My friend is named Alex"))
        assertFalse(shouldSyncUserProfile(listOf("family"), "My name is Alex"))
        assertTrue(shouldSyncUserProfile(listOf("name"), "আমার নাম শোয়াইকত"))
        assertTrue(shouldSyncUserProfile(listOf("user-name"), "Name: Alex"))
        assertTrue(shouldSyncUserProfile(listOf("profile"), "Name: Alex"))
        assertFalse(shouldSyncUserProfile(listOf("family", "work"), "My name is Alex"))
        assertFalse(shouldSyncUserProfile(emptyList(), "My name is Alex"))
    }
}
