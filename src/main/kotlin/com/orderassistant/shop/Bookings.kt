package com.orderassistant.shop

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One day's opening hours (Ghana time); [day] is ISO, 1 = Monday. */
data class DayHours(val day: Int = 1, val open: String = "09:00", val close: String = "18:00") {
    fun opens(): LocalTime = LocalTime.parse(open)
    fun closes(): LocalTime = LocalTime.parse(close)
}

/** A confirmed booking's time, which takes one of the shop's [ShopContext.capacity] places. */
data class BusyRange(val start: Instant, val end: Instant)

/**
 * The booking being put together (Phase C.3): the chosen start (local Ghana time, "2027-01-09T10:00") and, for a
 * service done either way, whether it's at the customer's home. Null fields aren't chosen yet.
 */
data class Booking(val start: String? = null, val atHome: Boolean? = null) {
    fun startTime(): LocalDateTime? = start?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
}

/** The booked time and place, for the order. */
data class BookedSlot(val start: Instant, val end: Instant, val atHome: Boolean)

/** What the customer said about when ("Saturday", "tomorrow morning", "Sat 10am"), read in code. */
data class TimeHint(val date: LocalDate? = null, val part: Part? = null, val time: LocalTime? = null) {
    enum class Part(val from: LocalTime, val to: LocalTime) {
        MORNING(LocalTime.MIN, LocalTime.NOON), AFTERNOON(LocalTime.NOON, LocalTime.of(17, 0)), EVENING(LocalTime.of(17, 0), LocalTime.MAX)
    }
}

/**
 * Free booking slots, computed in code from the shop's opening hours, its capacity and confirmed bookings. Times
 * are Ghana time (Africa/Accra, UTC all year). A slot starts on a [STEP]-minute mark, at least [MIN_NOTICE] minutes
 * from now, ends by closing time, and is free while fewer than capacity bookings overlap it.
 */
object Slots {
    val ZONE: ZoneId = ZoneId.of("Africa/Accra")
    const val STEP = 30L
    const val MIN_NOTICE = 60L
    const val HORIZON_DAYS = 14L
    const val MAX_ROWS = 10
    const val PER_DAY = 3
    const val DEFAULT_DURATION = 60

    fun instant(t: LocalDateTime): Instant = t.atZone(ZONE).toInstant()
    fun today(shop: ShopContext): LocalDate = LocalDate.ofInstant(shop.now, ZONE)

    fun isFree(shop: ShopContext, start: LocalDateTime, minutes: Int): Boolean {
        val end = start.plusMinutes(minutes.toLong())
        val hours = shop.hours.firstOrNull { it.day == start.dayOfWeek.value } ?: return false
        if (end.toLocalDate() != start.toLocalDate() || start.toLocalTime() < hours.opens() || end.toLocalTime() > hours.closes()) return false
        if (instant(start) < shop.now.plus(Duration.ofMinutes(MIN_NOTICE))) return false
        val s = instant(start); val e = instant(end)
        return shop.bookings.count { it.start < e && s < it.end } < shop.capacity
    }

    /** Every free start in the next [HORIZON_DAYS] days for a booking of [minutes]. */
    fun free(shop: ShopContext, minutes: Int): List<LocalDateTime> {
        val today = today(shop)
        return (0 until HORIZON_DAYS).flatMap { d ->
            val date = today.plusDays(d)
            val hours = shop.hours.firstOrNull { it.day == date.dayOfWeek.value } ?: return@flatMap emptyList()
            generateSequence(date.atTime(hours.opens())) { it.plusMinutes(STEP) }
                .takeWhile { !it.plusMinutes(minutes.toLong()).isAfter(date.atTime(hours.closes())) && it.toLocalDate() == date }
                .filter { isFree(shop, it, minutes) }.toList()
        }
    }

    /**
     * The slots to offer as list rows (at most [MAX_ROWS]): for a named day (and part of day), spread across it; else
     * up to [PER_DAY] spread across each day from the first free one. Falls back to the general offer when the named
     * day is full.
     */
    fun offer(free: List<LocalDateTime>, hint: TimeHint?): List<LocalDateTime> {
        val wanted = free.filter { t -> (hint?.date == null || t.toLocalDate() == hint.date) && (hint?.part == null || t.toLocalTime() in hint.part.from..<hint.part.to) }
        if (hint?.date != null && wanted.isNotEmpty()) return spread(wanted, MAX_ROWS)
        val pool = if (hint?.part != null && wanted.isNotEmpty()) wanted else free
        return pool.groupBy { it.toLocalDate() }.values.flatMap { spread(it, PER_DAY) }.take(MAX_ROWS)
    }

    private fun <T> spread(xs: List<T>, n: Int): List<T> =
        if (xs.size <= n) xs else (0 until n).map { xs[it * (xs.size - 1) / (n - 1).coerceAtLeast(1)] }.distinct()

    /** "Sat 9 Jan, 10:00": a list row title (at most 24 characters). */
    fun label(t: LocalDateTime): String = t.format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH))

    /** "Sat 9 Jan, 10:00–13:00". */
    fun range(start: Instant, end: Instant): String {
        val s = LocalDateTime.ofInstant(start, ZONE); val e = LocalDateTime.ofInstant(end, ZONE)
        return "${label(s)}–${e.format(DateTimeFormatter.ofPattern("HH:mm"))}"
    }
}

/** Reads days and times from what the customer wrote ("Saturday", "tomorrow at 2pm", "next Monday morning"). Pure code. */
object TimeHints {
    private val days = mapOf(
        "monday" to 1, "mon" to 1, "tuesday" to 2, "tue" to 2, "tues" to 2, "wednesday" to 3, "wed" to 3, "thursday" to 4,
        "thu" to 4, "thur" to 4, "thurs" to 4, "friday" to 5, "fri" to 5, "saturday" to 6, "sat" to 6, "sunday" to 7, "sun" to 7,
    )
    private val clock = Regex("""\b(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm|a\.m\.|p\.m\.)""")
    private val hhmm = Regex("""\b(\d{1,2})[:.](\d{2})\b""")
    private val atHour = Regex("""\bat\s+(\d{1,2})\b""")

    fun parse(text: String?, today: LocalDate): TimeHint? {
        val t = text?.lowercase()?.trim().orEmpty()
        if (t.isEmpty()) return null
        val words = Regex("[a-z]+").findAll(t).map { it.value }.toList()
        val date = when {
            "today" in words || "tonight" in words -> today
            "tomorrow" in words || "tmrw" in words || "tmr" in words -> today.plusDays(1)
            else -> words.firstNotNullOfOrNull { days[it] }?.let { d ->
                var date = today.with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.of(d)))
                if ("next" in words && date == today) date = date.plusWeeks(1)
                date
            }
        }
        val part = when {
            "morning" in words -> TimeHint.Part.MORNING
            "afternoon" in words -> TimeHint.Part.AFTERNOON
            "evening" in words || "tonight" in words -> TimeHint.Part.EVENING
            else -> null
        }
        val time = clock.find(t)?.let { m ->
            val h = m.groupValues[1].toInt() % 12 + if (m.groupValues[3].startsWith("p")) 12 else 0
            runCatching { LocalTime.of(h, m.groupValues[2].ifEmpty { "0" }.toInt()) }.getOrNull()
        } ?: hhmm.find(t)?.let { m -> runCatching { LocalTime.of(m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull() }
            ?: atHour.find(t)?.let { m -> m.groupValues[1].toInt().let { h -> runCatching { LocalTime.of(if (h in 1..7) h + 12 else h, 0) }.getOrNull() } }
        return if (date == null && part == null && time == null) null else TimeHint(date, part, time)
    }
}
