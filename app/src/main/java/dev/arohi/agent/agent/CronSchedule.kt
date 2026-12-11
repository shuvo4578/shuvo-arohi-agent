package dev.arohi.agent.agent

import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** A schedule that was written wrongly. The message is safe to show to the user and the model. */
class CronFormatException(message: String) : Exception(message)

/**
 * A 5-field cron schedule: minute, hour, day of month, month, day of week (0 or 7 is Sunday).
 * Each field takes a star (any value), a number, a range `a-b`, a step (star or range followed by `/n`),
 * or a comma list of those.
 * As in classic cron, when both day fields are restricted a day that matches either one counts.
 */
class CronSchedule private constructor(
    private val minutes: Set<Int>,
    private val hours: Set<Int>,
    private val days: Set<Int>,
    private val months: Set<Int>,
    private val weekdays: Set<Int>,
    private val anyDay: Boolean,
    private val anyWeekday: Boolean,
) {
    /** The first run time strictly after [after], or null when none comes within [SEARCH_YEARS] years. */
    fun next(after: ZonedDateTime): ZonedDateTime? {
        val limit = after.toLocalDateTime().plusYears(SEARCH_YEARS)
        var time = after.toLocalDateTime().truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
        while (time.isBefore(limit)) {
            time = when {
                time.monthValue !in months -> time.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay()
                !dayMatches(time) -> time.toLocalDate().plusDays(1).atStartOfDay()
                time.hour !in hours -> time.truncatedTo(ChronoUnit.HOURS).plusHours(1)
                time.minute !in minutes -> time.plusMinutes(1)
                else -> {
                    // Around a clock change the same local time can map to a moment that is not later.
                    val run = time.atZone(after.zone)
                    if (run.isAfter(after)) return run
                    time.plusMinutes(1)
                }
            }
        }
        return null
    }

    private fun dayMatches(time: LocalDateTime): Boolean {
        val day = time.dayOfMonth in days
        val weekday = time.dayOfWeek.value % DAYS_IN_WEEK in weekdays
        return if (anyDay || anyWeekday) day && weekday else day || weekday
    }

    companion object {
        private const val SEARCH_YEARS = 5L
        private const val DAYS_IN_WEEK = 7

        /** @throws CronFormatException when [expression] is not a valid 5-field schedule. */
        fun parse(expression: String): CronSchedule {
            val fields = expression.trim().split(Regex("\\s+"))
            if (fields.size != 5) {
                throw CronFormatException("A schedule needs 5 fields (minute hour day month weekday), got ${fields.size}")
            }
            return CronSchedule(
                minutes = field(fields[0], "minute", 0, 59),
                hours = field(fields[1], "hour", 0, 23),
                days = field(fields[2], "day", 1, 31),
                months = field(fields[3], "month", 1, 12),
                weekdays = field(fields[4], "weekday", 0, DAYS_IN_WEEK).mapTo(HashSet()) { it % DAYS_IN_WEEK },
                anyDay = fields[2].startsWith("*"),
                anyWeekday = fields[4].startsWith("*"),
            )
        }

        private fun field(text: String, name: String, min: Int, max: Int): Set<Int> {
            val values = HashSet<Int>()
            for (part in text.split(",")) {
                val stepped = "/" in part
                val range = part.substringBefore("/")
                val stride = if (stepped) number(part.substringAfter("/"), name, 1, max) else 1
                val (first, last) = when {
                    range == "*" -> min to max
                    "-" in range ->
                        number(range.substringBefore("-"), name, min, max) to number(range.substringAfter("-"), name, min, max)
                    else -> number(range, name, min, max).let { it to if (stepped) max else it }
                }
                if (first > last) throw CronFormatException("Bad $name range '$part': the start is after the end")
                for (value in first..last step stride) values += value
            }
            return values
        }

        private fun number(text: String, name: String, min: Int, max: Int): Int {
            val value = text.toIntOrNull()
                ?: throw CronFormatException("Bad $name '$text': use numbers, '*', ranges like 1-5 and steps like */15")
            if (value !in min..max) throw CronFormatException("Bad $name $value: it must be from $min to $max")
            return value
        }
    }
}
