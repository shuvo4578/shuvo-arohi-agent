package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

class NightConsolidationWindowTest {
    private val zone = ZoneId.of("Asia/Dhaka")

    @Test
    fun includesTheSelectedNightAndEarlyMorningHours() {
        assertTrue(NightConsolidationWindow.isNight(at(22, 0)))
        assertTrue(NightConsolidationWindow.isNight(at(23, 59)))
        assertTrue(NightConsolidationWindow.isNight(at(0, 0)))
        assertTrue(NightConsolidationWindow.isNight(at(5, 59)))
        assertFalse(NightConsolidationWindow.isNight(at(6, 0)))
        assertFalse(NightConsolidationWindow.isNight(at(21, 59)))
    }

    @Test
    fun runsImmediatelyInsideTheWindowAndWaitingOutsideIt() {
        assertEquals(0L, NightConsolidationWindow.millisUntilNextRun(at(23, 0)))
        assertEquals(0L, NightConsolidationWindow.millisUntilNextRun(at(2, 0)))
        assertEquals(Duration.ofHours(1).toMillis(), NightConsolidationWindow.millisUntilNextRun(at(21, 0)))
        assertEquals(Duration.ofHours(16).toMillis(), NightConsolidationWindow.millisUntilNextRun(at(6, 0)))
    }

    @Test
    fun followingRunAlwaysWaitsForTheNextNightStart() {
        assertEquals(Duration.ofHours(23).toMillis(), NightConsolidationWindow.millisUntilFollowingWindow(at(23, 0)))
        assertEquals(Duration.ofHours(20).toMillis(), NightConsolidationWindow.millisUntilFollowingWindow(at(2, 0)))
        assertEquals(Duration.ofHours(1).toMillis(), NightConsolidationWindow.millisUntilFollowingWindow(at(21, 0)))
        assertTrue(NightConsolidationWindow.millisUntilFollowingWindow(at(22, 0)) > 0L)
    }

    private fun at(hour: Int, minute: Int): ZonedDateTime = ZonedDateTime.of(2026, 11, 19, hour, minute, 0, 0, zone)
}
