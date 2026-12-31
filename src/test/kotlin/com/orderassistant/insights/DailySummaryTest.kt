package com.orderassistant.insights

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class DailySummaryTest {
    private val date = LocalDate.of(2026, 12, 31)
    private fun kpis(contacted: Long, confirmed: Long, revenue: Long) = Kpis(contacted, 0, confirmed, confirmed, revenue, confirmed, 0, 0, null, null)
    private val calm = Attention(0, null, null, null, 0, 0, 0, 0, null, 0, null)

    @Test
    fun `a busy day reads as one short message, with values the template can take`() {
        val s = DailySummary.compose(DailySummary.Inputs(
            "Ama's Closet", date, kpis(12, 3, 135000),
            Attention(1, "Kofi", "discount", null, 1, 2, 95000, 2, null, 3, "SNK|black|42"),
            unpaidOrders = 2, unpaidMinor = 92500, currency = "GHS", productNames = mapOf("snk" to "Air sneakers"),
        ))
        assertEquals(
            "Ama's Closet today (Thu 31 Dec): 12 people messaged you and 3 orders confirmed, worth GHS 1350. Still unpaid: 2 orders, GHS 925. " +
                "To send out: 2 orders. Needs you: 2 chats waiting for you; 3 people asked for sold-out Air sneakers black, size 42; 2 prices waiting for a yes.",
            s.text,
        )
        assertEquals(8, s.params.size)
        assertTrue(s.params.none { it.contains('\n') || it.contains('\t') || it.contains("    ") })
    }

    @Test
    fun `a quiet day says so, in the singular where it should`() {
        val s = DailySummary.compose(DailySummary.Inputs("Kofi\nKicks", date, kpis(1, 1, 45000), calm, 0, 0, "GHS"))
        assertEquals("Kofi Kicks today (Thu 31 Dec): 1 person messaged you and 1 order confirmed, worth GHS 450. Still unpaid: none. To send out: none. Nothing else needs you.", s.text)
        assertEquals("Kofi Kicks", s.params[0], "new lines are not allowed in template values")
    }

    @Test
    fun `phone numbers become WhatsApp ids`() {
        assertEquals("233241234567", DailySummary.waNumber("+233 24 123 4567"))
        assertEquals("233241234567", DailySummary.waNumber("024 123 4567"))
        assertEquals("233241234567", DailySummary.waNumber("233241234567"))
        assertEquals("447700900123", DailySummary.waNumber("+44 7700 900123"))
        assertNull(DailySummary.waNumber("123"))
    }

    @Test
    fun `a summary is due once a day, from the shop's hour in its own time zone`() {
        val accra = ZoneId.of("Africa/Accra")
        val id = UUID.randomUUID()
        val at1959 = Instant.parse("2026-12-31T19:59:00Z")
        val at2000 = Instant.parse("2026-12-31T20:00:00Z")
        assertFalse(DailySummaryService.isDue(SummaryCandidate(id, accra, 20, null), at1959))
        assertTrue(DailySummaryService.isDue(SummaryCandidate(id, accra, 20, null), at2000))
        assertTrue(DailySummaryService.isDue(SummaryCandidate(id, accra, 20, date.minusDays(1)), at2000))
        assertFalse(DailySummaryService.isDue(SummaryCandidate(id, accra, 20, date), at2000), "already sent today")
        assertTrue(DailySummaryService.isDue(SummaryCandidate(id, ZoneId.of("Asia/Tokyo"), 20, date.minusDays(1)), Instant.parse("2026-12-31T12:00:00Z")),
            "21:00 in Tokyo while it's noon in Accra: the shop's own clock decides")
    }
}
