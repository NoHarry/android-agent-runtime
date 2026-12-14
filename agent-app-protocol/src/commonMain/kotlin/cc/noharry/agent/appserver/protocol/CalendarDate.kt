package cc.noharry.agent.appserver.protocol

import kotlinx.serialization.Serializable

/**
 * A pure-Kotlin proleptic Gregorian calendar date (`YYYY-MM-DD`), independent of `java.time.LocalDate`.
 */
@Serializable
data class CalendarDate(
    val year: Int,
    val month: Int,
    val dayOfMonth: Int,
) : Comparable<CalendarDate> {
    init {
        require(month in 1..MONTHS_PER_YEAR) { "month must be 1..12, got $month" }
        val maxDay = daysInMonth(year, month)
        require(dayOfMonth in 1..maxDay) { "dayOfMonth must be 1..$maxDay for $year-$month, got $dayOfMonth" }
    }

    /** ISO-8601 day of week: 1 (Monday) through 7 (Sunday). */
    val isoDayOfWeek: Int
        get() = ((((toEpochDay() + EPOCH_THURSDAY_OFFSET) % DAYS_PER_WEEK) + DAYS_PER_WEEK) % DAYS_PER_WEEK).toInt() + 1

    /** Days since 1970-01-01 (negative for earlier dates). */
    fun toEpochDay(): Long {
        val y = year.toLong() - if (month <= 2) 1L else 0L
        val era = if (y >= 0L) y / YEARS_PER_ERA else (y - (YEARS_PER_ERA - 1L)) / YEARS_PER_ERA
        val yoe = y - era * YEARS_PER_ERA
        val m = month.toLong()
        val doy = (153L * (if (m > 2L) m - 3L else m + 9L) + 2L) / 5L + dayOfMonth.toLong() - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * DAYS_PER_ERA + doe - EPOCH_SHIFT_DAYS
    }

    fun plusDays(days: Long): CalendarDate = fromEpochDay(toEpochDay() + days)

    /** ISO-8601 date string (`YYYY-MM-DD`) using ASCII digits. */
    fun toIsoString(): String {
        val yearText = if (year < 0) "-${(-year).toString().padStart(4, '0')}" else year.toString().padStart(4, '0')
        return "$yearText-${month.toString().padStart(2, '0')}-${dayOfMonth.toString().padStart(2, '0')}"
    }

    override fun compareTo(other: CalendarDate): Int =
        compareValuesBy(this, other, CalendarDate::year, CalendarDate::month, CalendarDate::dayOfMonth)

    companion object {
        fun isLeapYear(year: Int): Boolean =
            (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

        fun daysInMonth(year: Int, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isLeapYear(year)) 29 else 28
            else -> throw IllegalArgumentException("Invalid month: $month")
        }

        fun fromEpochDay(epochDay: Long): CalendarDate {
            val z = epochDay + EPOCH_SHIFT_DAYS
            val era = if (z >= 0L) z / DAYS_PER_ERA else (z - (DAYS_PER_ERA - 1L)) / DAYS_PER_ERA
            val doe = z - era * DAYS_PER_ERA
            val yoe = (doe - doe / 1460L + doe / 36524L - doe / (DAYS_PER_ERA - 1L)) / 365L
            val y = yoe + era * YEARS_PER_ERA
            val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
            val mp = (5L * doy + 2L) / 153L
            val d = doy - (153L * mp + 2L) / 5L + 1L
            val m = mp + if (mp < 10L) 3L else -9L
            val year = (y + if (m <= 2L) 1L else 0L).toInt()
            return CalendarDate(year, m.toInt(), d.toInt())
        }

        /** The local calendar date at [epochMillis] under [offset]. */
        fun fromEpochMillis(epochMillis: Long, offset: UtcOffset = UtcOffset.UTC): CalendarDate =
            fromEpochDay(floorDiv(epochMillis + offset.totalMillis, MILLIS_PER_DAY))

        /** Parses an ISO-8601 date (`YYYY-MM-DD`), returning null if malformed or out of calendar bounds. */
        fun parseIso(text: String): CalendarDate? {
            val match = ISO_DATE_PATTERN.matchEntire(text.trim()) ?: return null
            val year = match.groupValues[1].toIntOrNull() ?: return null
            val month = match.groupValues[2].toIntOrNull() ?: return null
            val day = match.groupValues[3].toIntOrNull() ?: return null
            return runCatching { CalendarDate(year, month, day) }.getOrNull()
        }
    }
}

/**
 * A fixed offset from UTC in seconds (e.g. `+08:00` = `28800`), independent of `java.time.ZoneId`.
 */
@Serializable
data class UtcOffset(val totalSeconds: Int) {
    init {
        require(totalSeconds in -MAX_OFFSET_SECONDS..MAX_OFFSET_SECONDS) {
            "UtcOffset totalSeconds must be within ±18 hours, got $totalSeconds"
        }
    }

    val totalMillis: Long get() = totalSeconds * MILLIS_PER_SECOND

    companion object {
        val UTC = UtcOffset(0)

        fun ofHours(hours: Int): UtcOffset = UtcOffset(hours * SECONDS_PER_HOUR)

        fun ofMinutes(minutes: Int): UtcOffset = UtcOffset(minutes * SECONDS_PER_MINUTE)

        fun ofHoursMinutes(hours: Int, minutes: Int = 0): UtcOffset {
            require(minutes in -(MINUTES_PER_HOUR - 1)..(MINUTES_PER_HOUR - 1)) {
                "minutes must be in -59..59, got $minutes"
            }
            require((hours >= 0 && minutes >= 0) || (hours <= 0 && minutes <= 0)) {
                "hours and minutes must have the same sign: $hours, $minutes"
            }
            return UtcOffset(hours * SECONDS_PER_HOUR + minutes * SECONDS_PER_MINUTE)
        }
    }
}

private fun floorDiv(a: Long, b: Long): Long {
    val q = a / b
    return if ((a xor b) < 0L && q * b != a) q - 1L else q
}

private const val MONTHS_PER_YEAR = 12
private const val DAYS_PER_WEEK = 7L
private const val EPOCH_THURSDAY_OFFSET = 3L
private const val YEARS_PER_ERA = 400L
private const val DAYS_PER_ERA = 146_097L
private const val EPOCH_SHIFT_DAYS = 719_468L
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60
private const val MINUTES_PER_HOUR = 60
private const val SECONDS_PER_HOUR = 3_600
private const val MILLIS_PER_DAY = 86_400_000L
private const val MAX_OFFSET_SECONDS = 18 * SECONDS_PER_HOUR
private val ISO_DATE_PATTERN = Regex("""^(-?\d{4})-(\d{2})-(\d{2})$""")
