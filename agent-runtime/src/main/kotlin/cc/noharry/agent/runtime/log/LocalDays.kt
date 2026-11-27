package cc.noharry.agent.runtime.log

import java.util.TimeZone

/**
 * The local day of a record (`docs/design/log-as-source-detail.md` 3.3, P6): the record carries the device's offset from
 * UTC when it was appended (`run.started.zoneOffsetMin`, `usage.recorded.zoneOffsetMin`), and its day is its time `t`
 * moved by that offset, so a fold gives the same day whatever the device's zone is when it folds. A record without an
 * offset (none was written before the field) counts in UTC.
 */
internal object LocalDays {
    private const val MILLIS_PER_MINUTE = 60_000L
    private const val MILLIS_PER_DAY = 86_400_000L

    /** The device's offset from UTC at [atMillis], in minutes, as its default zone says now. */
    fun offsetMinutes(atMillis: Long): Int = (TimeZone.getDefault().getOffset(atMillis) / MILLIS_PER_MINUTE).toInt()

    /** The day (`YYYY-MM-DD`) that [atMillis] falls on at [offsetMinutes] from UTC (UTC when null). */
    fun day(atMillis: Long, offsetMinutes: Int?): String {
        val local = atMillis + (offsetMinutes ?: 0) * MILLIS_PER_MINUTE
        return civil(floorDiv(local, MILLIS_PER_DAY))
    }

    /** The proleptic Gregorian date of [epochDay] (days since 1970-01-01), `YYYY-MM-DD`; Howard Hinnant's days-to-civil. */
    private fun civil(epochDay: Long): String {
        val z = epochDay + 719_468
        val era = floorDiv(z, 146_097)
        val dayOfEra = z - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val shifted = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * shifted + 2) / 5 + 1
        val month = if (shifted < 10) shifted + 3 else shifted - 9
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        return "%04d-%02d-%02d".format(java.util.Locale.ROOT, year, month, day)
    }

    /** [a] divided by [b] > 0, rounded down. */
    private fun floorDiv(a: Long, b: Long): Long = if (a >= 0) a / b else -((-a + b - 1) / b)
}
