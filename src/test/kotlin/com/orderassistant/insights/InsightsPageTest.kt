package com.orderassistant.insights

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class InsightsPageTest {
    private val zone = ZoneId.of("Africa/Accra")
    private val now = Instant.parse("2026-12-31T12:00:00Z")
    private val period = Period(Period.DAYS_30, zone, LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 31))

    private fun inputs(
        stock: List<DemandRow> = emptyList(), notSold: List<DemandRow> = emptyList(), areas: List<DemandRow> = emptyList(),
        handoffs: List<CountRow> = emptyList(), carts: List<StaleCart> = emptyList(), firstTurnAt: Instant? = null,
    ) = InsightsPage.Inputs(period, stock, notSold, areas, handoffs, carts,
        mapOf("snk" to ("Air sneakers" to 45000L)), firstTurnAt, "GHS", now)

    @Test
    fun `sold-out demand uses product names and estimates what was missed`() {
        val v = InsightsPage.build(inputs(stock = listOf(
            DemandRow("snk|black|42", 3, now.minus(Duration.ofHours(2))),
            DemandRow("old|red|", 1, now.minus(Duration.ofDays(1))),
        )))
        assertEquals("Air sneakers black, size 42", v.stock[0].label)
        assertEquals("GHS 1350", v.stock[0].missed)
        assertNull(v.stock[1].missed, "no price, no estimate")
        assertEquals("GHS 1350", v.stockMissed)
        assertFalse(v.empty)
    }

    @Test
    fun `carts can be followed up only inside the 24-hour window`() {
        val open = StaleCart(UUID.randomUUID(), UUID.randomUUID(), "Esi", "1 × Air sneakers", 47500, now.minus(Duration.ofHours(5)), now.minus(Duration.ofHours(5)))
        val closed = open.copy(orderId = UUID.randomUUID(), lastInboundAt = now.minus(Duration.ofHours(30)), followedUpAt = now.minus(Duration.ofHours(2)))
        val v = InsightsPage.build(inputs(carts = listOf(open, closed)))
        assertTrue(v.carts[0].canFollowUp)
        assertEquals("19 h 0 min", v.carts[0].windowLeft)
        assertNull(v.carts[0].followedUp)
        assertFalse(v.carts[1].canFollowUp)
        assertEquals("31 Dec, 10:00", v.carts[1].followedUp)
        assertEquals("GHS 950", v.cartsValue)
    }

    @Test
    fun `places and mentions read nicely, and the page says when counting started`() {
        val v = InsightsPage.build(inputs(
            notSold = listOf(DemandRow("jordan 4", 2, now)),
            areas = listOf(DemandRow("bolgatanga market", 1, now)),
            handoffs = listOf(CountRow("wants a discount", 3), CountRow("complaint", 1)),
            firstTurnAt = Instant.parse("2026-12-20T09:00:00Z"),
        ))
        assertEquals("Jordan 4", v.notSold.single().label)
        assertEquals("Bolgatanga Market", v.areas.single().label)
        assertEquals(listOf("Wants a discount", "Complaint"), v.handoffs.map { it.label })
        assertEquals(4, v.handoffTotal)
        assertEquals(LocalDate.of(2026, 12, 20), v.since)
        assertTrue(InsightsPage.build(inputs()).empty)
    }
}
