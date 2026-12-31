package com.orderassistant.inbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class ChatViewTest {

    private val zone = ZoneId.of("Africa/Accra")
    private val view = ChatView(zone, mapOf("snk" to "Air sneakers"), JsonMapper.builder().build())
    private val now = Instant.parse("2026-12-31T10:05:00Z")

    private fun msg(direction: String, at: Instant, text: String? = "hi", modality: String = "TEXT", sentBy: String? = null, intent: String? = null,
                    route: String? = null, products: String? = null, kind: String? = null, detail: String? = null, transcript: String? = null) =
        ChatMessage(UUID.randomUUID(), direction, modality, text, transcript, at, sentBy, intent, route, products, kind, detail)

    @Test
    fun `chips say what the bot understood`() {
        assertEquals("order · Air sneakers black 42 ×2",
            view.chip(msg("IN", now, intent = "PLACE_ORDER", route = "PROPOSE_ORDER", products = """[{"code":"SNK","colour":"black","size":"42","qty":2}]""")))
        assertEquals("order · Air sneakers black 42 · sold out",
            view.chip(msg("IN", now, intent = "PLACE_ORDER", route = "CLARIFY", products = """[{"code":"SNK","colour":"black","size":"42","qty":1}]""", kind = "STOCK")))
        assertEquals("order · wig · not in your catalog: wig",
            view.chip(msg("IN", now, intent = "PLACE_ORDER", route = "CLARIFY", products = """[{"mention":"wig","qty":1}]""", kind = "PRODUCT", detail = "wig")))
        assertEquals("question · handed to you (wants a discount)", view.chip(msg("IN", now, intent = "ASK_QUESTION", route = "HAND_OFF", detail = "wants a discount")))
        assertEquals("tapped confirm", view.chip(msg("IN", now, route = "CONFIRM_ORDER")))
        assertNull(view.chip(msg("IN", now)), "messages from before turns were recorded have no chip")
    }

    @Test
    fun `bubbles group by day, voice notes show their transcript, sides follow the sender`() {
        val b = view.bubbles(listOf(
            msg("IN", now.minus(Duration.ofDays(1)), "Hello"),
            msg("IN", now, null, modality = "VOICE_NOTE", transcript = "Two pairs"),
            msg("OUT", now.plusSeconds(4), "Sure", sentBy = "AGENT"),
            msg("OUT", now.plusSeconds(60), "From Ama", sentBy = "SELLER"),
        ), today = LocalDate.of(2026, 12, 31))
        assertEquals(listOf("Yesterday", "Today", null, null), b.map { it.day })
        assertEquals(listOf("customer", "customer", "bot", "seller"), b.map { it.side })
        assertTrue(b[1].voice); assertEquals("Two pairs", b[1].transcript); assertNull(b[1].text)
        assertEquals("10:05", b[1].time)
    }

    @Test
    fun `inbox rows show who needs the seller`() {
        val chats = listOf(
            ChatSummary(UUID.randomUUID(), "Kofi Mensah", null, "Can you do 850?", "TEXT", "IN", now, null, "wants a discount", 3),
            ChatSummary(UUID.randomUUID(), "esi", null, null, "VOICE_NOTE", "IN", now.minus(Duration.ofDays(1)), now.plus(Duration.ofHours(3)), null, 0),
            ChatSummary(UUID.randomUUID(), "+233 20", null, "Thanks", "TEXT", "OUT", now.minus(Duration.ofDays(5)), null, null, 2, "SELLER"),
        )
        val rows = view.rows(chats, chats[0].customerId, LocalDate.of(2026, 12, 31), now)
        assertEquals(listOf("Asked for you", "You're handling", "Repeat"), rows.map { it.tag })
        assertEquals(listOf("10:05", "Yesterday", "26 Dec"), rows.map { it.time })
        assertEquals(listOf("Can you do 850?", "Voice note", "You: Thanks"), rows.map { it.preview })
        assertEquals(listOf("KM", "E", "#"), rows.map { it.initials })
        assertTrue(rows[0].active); assertFalse(rows[1].active)
    }

    @Test
    fun `the 24-hour window`() {
        val last = now.minus(Duration.ofMinutes(11))
        assertTrue(CustomerServiceWindow.isOpen(last, now))
        assertEquals("23 h 49 min", CustomerServiceWindow.timeLeft(last, now))
        assertFalse(CustomerServiceWindow.isOpen(now.minus(Duration.ofHours(25)), now))
        assertNull(CustomerServiceWindow.timeLeft(now.minus(Duration.ofHours(24)), now))
        assertFalse(CustomerServiceWindow.isOpen(null, now))
        assertEquals("1 min", CustomerServiceWindow.timeLeft(now.minus(Duration.ofHours(24)).plusSeconds(20), now))
    }
}
