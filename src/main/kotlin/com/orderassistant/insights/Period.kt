package com.orderassistant.insights

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * A range of whole days in the shop's time zone (Phase I metric rules). [from] and [to] are inclusive.
 * Every insight is compared with [previous]: the same number of days just before.
 */
data class Period(val key: String, val zone: ZoneId, val from: LocalDate, val to: LocalDate) {
    init { require(!to.isBefore(from)) { "Period ends before it starts" } }

    val start: Instant get() = from.atStartOfDay(zone).toInstant()
    val end: Instant get() = to.plusDays(1).atStartOfDay(zone).toInstant()
    val days: Int get() = (ChronoUnit.DAYS.between(from, to) + 1).toInt()

    fun previous(): Period = Period("previous", zone, from.minusDays(days.toLong()), from.minusDays(1))

    /** Every day of the period, oldest first. */
    fun dates(): List<LocalDate> = (0 until days).map { from.plusDays(it.toLong()) }

    val label: String get() = when (key) {
        TODAY -> "today"
        DAYS_7 -> "the last 7 days"
        DAYS_30 -> "the last 30 days"
        else -> if (from == to) DAY.format(from) else "${DAY.format(from)} to ${DAY.format(to)}"
    }

    /** Fits after "How your shop did …". */
    val during: String get() = when (key) {
        TODAY -> "today"
        DAYS_7, DAYS_30 -> "in $label"
        else -> if (from == to) "on ${DAY.format(from)}" else "from ${DAY.format(from)} to ${DAY.format(to)}"
    }

    /** Query string that reopens this period, for links and exports. */
    val query: String get() = if (key == CUSTOM) "period=custom&from=$from&to=$to" else "period=$key"

    companion object {
        const val TODAY = "today"
        const val DAYS_7 = "7d"
        const val DAYS_30 = "30d"
        const val CUSTOM = "custom"
        /** Custom ranges are capped so a query can't scan years of messages. */
        const val MAX_DAYS = 366
        private val DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)

        /** Reads the period picker; anything unknown or invalid falls back to the last 7 days. */
        fun of(key: String?, from: String?, to: String?, zone: ZoneId, today: LocalDate = LocalDate.now(zone)): Period = when (key) {
            TODAY -> Period(TODAY, zone, today, today)
            DAYS_30 -> Period(DAYS_30, zone, today.minusDays(29), today)
            CUSTOM -> custom(from, to, zone, today) ?: last7(zone, today)
            else -> last7(zone, today)
        }

        private fun last7(zone: ZoneId, today: LocalDate) = Period(DAYS_7, zone, today.minusDays(6), today)

        private fun custom(from: String?, to: String?, zone: ZoneId, today: LocalDate): Period? {
            val f = runCatching { LocalDate.parse(from) }.getOrNull() ?: return null
            val t = (runCatching { LocalDate.parse(to) }.getOrNull() ?: today).coerceAtMost(today)
            if (t.isBefore(f) || ChronoUnit.DAYS.between(f, t) >= MAX_DAYS) return null
            return Period(CUSTOM, zone, f, t)
        }

        fun zoneOf(id: String?): ZoneId = runCatching { ZoneId.of(id ?: "Africa/Accra") }.getOrDefault(ZoneId.of("Africa/Accra"))
    }
}
