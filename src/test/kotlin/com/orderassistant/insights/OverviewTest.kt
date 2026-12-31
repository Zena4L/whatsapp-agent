package com.orderassistant.insights

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class OverviewTest {

    private val zone = ZoneId.of("Africa/Accra")
    private val today = LocalDate.of(2026, 12, 31)

    private fun kpis(contacted: Long = 0, newOnes: Long = 0, confirmed: Long = 0, kept: Long = 0, revenue: Long = 0, customers: Long = 0) =
        Kpis(contacted, newOnes, confirmed, kept, revenue, customers, 0, 0, 9.0, 40.0)

    private fun inputs(period: Period, now: Kpis, before: Kpis, funnel: Funnel = Funnel(10, 8, 6, 5, 2)) = Overview.Inputs(
        period = period, now = now, before = before,
        chartDays = Period(Period.DAYS_7, zone, period.to.minusDays(6), period.to).dates().mapIndexed { i, d -> DayCount(d, i.toLong(), (i / 2).toLong()) },
        revenueByDay = List(period.days) { 0L },
        funnel = funnel,
        intents = mapOf("PLACE_ORDER" to 6L, "ASK_QUESTION" to 3L, "OTHER" to 1L),
        modalities = mapOf("TEXT" to 6L, "VOICE_NOTE" to 3L, "AUDIO" to 1L),
        busy = List(7) { d -> List(12) { h -> if (d == 5 && h == 9) 7L else 0L } },
        products = listOf(ProductStat("SNK", "Sneaker", 4, 2, 90000)),
        regions = listOf(RegionStat("Greater Accra", false, 3), RegionStat("Ashanti", true, 1)),
        firstTurnAt = null, currency = "GHS",
    )

    @Test
    fun `tiles compare with the previous period`() {
        val v = Overview.build(inputs(Period.of("7d", null, null, zone, today), kpis(10, 7, 4, 3, 135000, 4), kpis(8, 5, 4, 4, 100000, 2)))
        val (people, orders, revenue, conversion, reply) = v.tiles
        assertEquals("10", people.value); assertEquals("+25%", people.delta); assertEquals("good", people.tone)
        assertEquals("7 new, 3 returning", people.note)
        assertEquals("same", orders.delta); assertEquals("1 cancelled later", orders.note)
        assertEquals("GHS 1350", revenue.value); assertEquals("Average order GHS 450", revenue.note)
        assertEquals("40%", conversion.value); assertEquals("+15 pts", conversion.delta)
        assertEquals("9 s", reply.value); assertEquals("9 in 10 answered within 40 s", reply.note)
    }

    @Test
    fun `notes explain the charts in words`() {
        val v = Overview.build(inputs(Period.of("7d", null, null, zone, today), kpis(10, 7), kpis()))
        assertEquals("The biggest drop is got a price → confirmed: 3 people.", v.funnelNote)
        assertTrue(v.funnelFollowUp)
        assertEquals("40% of messages were voice notes.", v.voiceNote)
        assertEquals("Peak: Saturday 6–8 pm. The bot answered in a median of 9 s.", v.peakNote)
        assertEquals("1 of 4 orders went by bus.", v.regionNote)
        assertEquals(listOf("Ordering", "Questions (price, stock, delivery)", "Greetings, other"), v.intents.map { it.label })
        assertEquals(listOf(100, 80, 60, 50, 20), v.funnel.map { it.percent })
        assertEquals("new", v.tiles[0].delta)
    }

    @Test
    fun `today shows the week it ends, with today picked out`() {
        val v = Overview.build(inputs(Period.of("today", null, null, zone, today), kpis(), kpis()))
        assertEquals(7, v.daily.bars.size)
        assertEquals(listOf(false, false, false, false, false, false, true), v.daily.bars.map { it.highlight })
        assertNull(v.dailyNote)
        assertTrue(v.empty)
        assertNull(v.tiles[0].delta)
    }

    @Test
    fun `attention items and small formats`() {
        val now = Instant.parse("2026-12-31T12:00:00Z")
        val items = Overview.attention(
            Attention(1, "Kofi", "wants a discount", now.minusSeconds(720), 1, 2, 156000, 0, null, 3, "SNK|black|42"), "GHS", now,
        )
        assertEquals(listOf(2L, 0L, 2L, 3L), items.map { it.count })
        assertEquals("Kofi: wants a discount · 12 min ago", items[0].detail)
        assertEquals("urgent", items[0].tone)
        assertEquals("calm", items[1].tone)
        assertEquals("GHS 1560 in carts", items[2].detail)
        assertEquals("Most asked: SNK black, size 42", items[3].detail)
        assertEquals("Air sneakers black, size 42", Overview.stockLabel("SNK|black|42", mapOf("snk" to "Air sneakers")))
        assertEquals("Air sneakers", Overview.stockLabel("SNK|null|null", mapOf("snk" to "Air sneakers")))
        assertEquals("10 am–12 pm", Overview.hourRange(10))
        assertEquals("10 pm–12 am", Overview.hourRange(22))
        assertEquals("4 min", Overview.seconds(250.0))
        assertEquals("−50%", Overview.change(1, 2))
    }

    @Test
    fun `the abandoned-cart wait reads naturally`() {
        org.junit.jupiter.api.Assertions.assertEquals("2 h", Overview.waitLabel(java.time.Duration.ofHours(2)))
        org.junit.jupiter.api.Assertions.assertEquals("90 min", Overview.waitLabel(java.time.Duration.ofMinutes(90)))
        org.junit.jupiter.api.Assertions.assertEquals("1 day", Overview.waitLabel(java.time.Duration.ofHours(24)))
    }
}
