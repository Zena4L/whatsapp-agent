package com.orderassistant.customers

import com.orderassistant.inbox.ChatMessage
import com.orderassistant.orders.OrderEventRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class CustomersViewTest {
    private val zone = ZoneId.of("Africa/Accra")
    private val now = Instant.parse("2026-12-31T12:00:00Z")

    @Test
    fun `tags are trimmed, de-duplicated ignoring case, cut and capped`() {
        assertEquals(listOf("VIP", "pays on delivery"), CustomersView.parseTags(" VIP, pays   on delivery , vip,,"))
        assertEquals(emptyList<String>(), CustomersView.parseTags("  "))
        assertEquals(CustomersView.MAX_TAG_LENGTH, CustomersView.parseTags("x".repeat(60)).single().length)
        assertEquals(CustomersView.MAX_TAGS, CustomersView.parseTags((1..15).joinToString(",") { "t$it" }).size)
    }

    @Test
    fun `the badge shows what matters most`() {
        val old = now.minus(Duration.ofDays(30))
        assertEquals("Asked for you", CustomersView.badge(true, now.plusSeconds(60), 3, old, now).first)
        assertEquals("You're handling", CustomersView.badge(false, now.plusSeconds(60), 3, old, now).first)
        assertEquals("You're handling", CustomersView.badge(false, now.plusSeconds(60), 0, old, now).first)
        assertEquals("Repeat buyer", CustomersView.badge(false, now.minusSeconds(60), 2, old, now).first)
        assertEquals("Bought once", CustomersView.badge(false, null, 1, old, now).first)
        assertEquals("New", CustomersView.badge(false, null, 0, now.minus(Duration.ofDays(2)), now).first)
        assertNull(CustomersView.badge(false, null, 0, old, now).first)
    }

    @Test
    fun `history mixes messages, order changes and hand-offs, newest first, with day headings`() {
        val order = UUID.fromString("abcdef12-0000-0000-0000-000000000000")
        val t0 = Instant.parse("2026-12-30T10:00:00Z")
        val messages = listOf(
            msg("IN", "AUDIO", null, t0, transcript = "Do you have the black one"),
            msg("OUT", "TEXT", "Yes, GHS 450", t0.plusSeconds(30), sentBy = "AGENT"),
            msg("OUT", "TEXT", "On its way", now.minusSeconds(600), sentBy = "SELLER"),
        )
        val events = listOf(CustomerOrderEvent(order, OrderEventRow("PENDING_CONFIRMATION", "CONFIRMED", "CUSTOMER", null, null, t0.plusSeconds(60))))
        val handoffs = listOf(CustomerHandoff("wants a discount", t0.plusSeconds(90), now.minusSeconds(3600)))

        val h = CustomersView.history(messages, events, handoffs, zone, { if (it.direction == "IN") "order" else null }, LocalDate.of(2026, 12, 31))

        assertEquals(listOf("You replied", "Hand-off resolved", "Handed to you", "Order #ABCDEF · Confirmed", "Bot replied", "Sent a voice note"), h.map { it.title })
        assertEquals(listOf("Today", null, "Yesterday", null, null, null), h.map { it.day })
        assertEquals("“Do you have the black one” — Understood: order", h.last().text)
        assertEquals("/console/orders/$order", h[3].link)
        assertEquals("good", h[3].tone)
        assertEquals("plain", h[2].tone, "a resolved hand-off isn't shown as open")
    }

    private fun msg(direction: String, modality: String, text: String?, at: Instant, sentBy: String? = null, transcript: String? = text) =
        ChatMessage(UUID.randomUUID(), direction, modality, text, if (modality == "AUDIO") transcript else null,
            at, sentBy, null, null, null, null, null)
}
