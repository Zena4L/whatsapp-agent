package com.orderassistant.insights

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PeriodTest {

    private val accra = ZoneId.of("Africa/Accra")
    private val today = LocalDate.of(2026, 12, 31)

    @Test
    fun `the picker keys give whole days ending today`() {
        assertEquals(Period(Period.TODAY, accra, today, today), Period.of("today", null, null, accra, today))
        assertEquals(LocalDate.of(2026, 12, 25), Period.of("7d", null, null, accra, today).from)
        assertEquals(30, Period.of("30d", null, null, accra, today).days)
    }

    @Test
    fun `anything unknown or invalid falls back to 7 days`() {
        for ((key, from, to) in listOf(
            Triple(null, null, null), Triple("year", null, null), Triple("custom", "not a date", null),
            Triple("custom", "2026-12-20", "2026-12-10"), Triple("custom", "2024-01-01", "2026-12-31"),
        )) {
            assertEquals(Period.DAYS_7, Period.of(key, from, to, accra, today).key, "$key $from $to")
        }
    }

    @Test
    fun `a custom range can't end in the future`() {
        val p = Period.of("custom", "2026-12-01", "2027-02-01", accra, today)
        assertEquals(today, p.to)
        assertEquals("period=custom&from=2026-12-01&to=2026-12-31", p.query)
        assertEquals("1 Dec 2026 to 31 Dec 2026", p.label)
        assertEquals("from 1 Dec 2026 to 31 Dec 2026", p.during)
        assertEquals("in the last 7 days", Period.of("7d", null, null, accra, today).during)
    }

    @Test
    fun `days start at midnight in the shop's time zone`() {
        val p = Period.of("today", null, null, ZoneId.of("Africa/Lagos"), today)  // UTC+1
        assertEquals(Instant.parse("2026-12-30T23:00:00Z"), p.start)
        assertEquals(Instant.parse("2026-12-31T23:00:00Z"), p.end)
        val accraToday = Period.of("today", null, null, accra, today)
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"), accraToday.start)
    }

    @Test
    fun `the previous period is the same length, just before`() {
        val p = Period.of("7d", null, null, accra, today)
        val prev = p.previous()
        assertEquals(LocalDate.of(2026, 12, 18), prev.from)
        assertEquals(LocalDate.of(2026, 12, 24), prev.to)
        assertEquals(p.start, prev.end)
        assertEquals(7, p.dates().size)
        assertEquals(today, p.dates().last())
    }

    @Test
    fun `an unknown time zone falls back to Accra`() {
        assertEquals(accra, Period.zoneOf("Mars/Olympus"))
        assertEquals(accra, Period.zoneOf(null))
        assertEquals(ZoneId.of("Africa/Lagos"), Period.zoneOf("Africa/Lagos"))
    }
}
