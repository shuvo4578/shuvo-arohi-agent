package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CronScheduleTest {
    private val dhaka = ZoneId.of("Asia/Dhaka")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: ZoneId = dhaka): ZonedDateTime =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone)

    private fun next(expression: String, after: ZonedDateTime): ZonedDateTime? = CronSchedule.parse(expression).next(after)

    @Test
    fun everyMinuteRunsOnTheNextMinute() {
        val after = at(2026, 11, 13, 10, 15).plusSeconds(30)
        assertEquals(at(2026, 11, 13, 10, 16), next("* * * * *", after))
    }

    @Test
    fun theCurrentMinuteIsNeverReturned() {
        assertEquals(at(2026, 11, 14, 7, 0), next("0 7 * * *", at(2026, 11, 13, 7, 0)))
    }

    @Test
    fun dailyTimeLaterToday() {
        assertEquals(at(2026, 11, 13, 7, 30), next("30 7 * * *", at(2026, 11, 13, 6, 0)))
    }

    @Test
    fun stepsAndLists() {
        assertEquals(at(2026, 11, 13, 10, 30), next("*/15 * * * *", at(2026, 11, 13, 10, 16)))
        assertEquals(at(2026, 11, 13, 18, 0), next("0 9,18 * * *", at(2026, 11, 13, 9, 0)))
        assertEquals(at(2026, 11, 13, 10, 40), next("10/30 * * * *", at(2026, 11, 13, 10, 10)))
    }

    @Test
    fun weekdayRangeSkipsTheWeekend() {
        // 2026-11-13 is a Friday, so the next Monday-to-Friday run after it is Monday the 16th.
        assertEquals(at(2026, 11, 16, 9, 0), next("0 9 * * 1-5", at(2026, 11, 13, 9, 0)))
    }

    @Test
    fun sundayIsBothZeroAndSeven() {
        val sunday = at(2026, 11, 15, 8, 0)
        assertEquals(sunday, next("0 8 * * 0", at(2026, 11, 13, 9, 0)))
        assertEquals(sunday, next("0 8 * * 7", at(2026, 11, 13, 9, 0)))
    }

    @Test
    fun eitherDayFieldMatchesWhenBothAreSet() {
        // The 20th or any Monday: Monday the 16th comes first.
        assertEquals(at(2026, 11, 16, 0, 0), next("0 0 20 * 1", at(2026, 11, 13, 9, 0)))
    }

    @Test
    fun monthAndYearRollOver() {
        assertEquals(at(2027, 1, 1, 0, 0), next("0 0 1 1 *", at(2026, 11, 13, 9, 0)))
        assertEquals(at(2028, 2, 29, 12, 0), next("0 12 29 2 *", at(2026, 11, 13, 9, 0)))
    }

    @Test
    fun aDateThatNeverComesGivesNull() {
        assertNull(next("0 0 31 2 *", at(2026, 11, 13, 9, 0)))
    }

    @Test
    fun aTimeSkippedByTheClockChangeMovesForward() {
        // In New York 02:30 does not exist on 2027-03-14; the run lands on 03:30 that day.
        val newYork = ZoneId.of("America/New_York")
        assertEquals(at(2027, 3, 14, 3, 30, newYork), next("30 2 * * *", at(2027, 3, 13, 12, 0, newYork)))
    }

    @Test
    fun badSchedulesAreRejected() {
        val bad = listOf("", "* * * *", "* * * * * *", "60 * * * *", "* 24 * * *", "* * 0 * *", "* * * 13 *", "* * * * 8", "5-1 * * * *", "*/0 * * * *", "a * * * *", "1,,2 * * * *")
        for (expression in bad) {
            assertThrows(expression, CronFormatException::class.java) { CronSchedule.parse(expression) }
        }
    }
}
