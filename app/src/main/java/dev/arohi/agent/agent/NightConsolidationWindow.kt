package dev.arohi.agent.agent

import java.time.Duration
import java.time.ZonedDateTime

/** Local-time window selected for overnight memory consolidation. */
object NightConsolidationWindow {
    fun isNight(time: ZonedDateTime): Boolean = time.hour >= NIGHT_START_HOUR || time.hour < NIGHT_END_HOUR

    /** Delay until the next night start; zero while already inside the window. */
    fun millisUntilNextRun(time: ZonedDateTime): Long =
        if (isNight(time)) 0L else millisUntilFollowingWindow(time)

    /** Delay until the next 22:00 start, always in the future so a run never repeats immediately. */
    fun millisUntilFollowingWindow(time: ZonedDateTime): Long {
        val start = time.toLocalDate().atTime(NIGHT_START_HOUR, 0).atZone(time.zone)
            .let { if (time.hour >= NIGHT_START_HOUR) it.plusDays(1) else it }
        return Duration.between(time, start).toMillis().coerceAtLeast(1L)
    }

    private const val NIGHT_START_HOUR = 22
    private const val NIGHT_END_HOUR = 6
}
