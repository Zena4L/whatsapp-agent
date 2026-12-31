package com.orderassistant.whatsapp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.time.Instant

class InboundNormalizerTest {
    private val mapper = jacksonObjectMapper()
    private val normalizer = InboundNormalizer()

    private fun fixture(name: String): List<NormalizedMessage> {
        val json = javaClass.getResource("/fixtures/webhooks/$name.json")!!.readText()
        return normalizer.normalize(mapper.readValue<WebhookPayload>(json))
    }

    @Test
    fun text() {
        val m = fixture("text").single()
        assertEquals(Modality.TEXT, m.modality)
        assertEquals("pls 2 black sneakers sz 42, madina sat", m.text)
        assertEquals("PHONE_NUMBER_ID", m.businessPhoneNumberId)
        assertEquals("wamid.TEXT001", m.waMessageId)
        assertEquals("233200000001", m.customerUserId)
        assertEquals("233200000001", m.customerPhone)
        assertEquals("Kofi", m.customerName)
        assertEquals(Instant.ofEpochSecond(1798675200), m.timestamp)
        assertNull(m.replyToWaMessageId)
    }

    @Test
    fun `location pin (P D_4)`() {
        val m = fixture("location").single()
        assertEquals(Modality.LOCATION, m.modality)
        assertEquals(4.8982, m.location!!.lat)
        assertEquals(-1.7603, m.location!!.lng)
        assertEquals("Market Circle", m.location!!.name)
        assertEquals("📍 Market Circle, Takoradi", m.text)
    }

    @Test
    fun `voice note`() {
        val m = fixture("voice_note").single()
        assertEquals(Modality.VOICE_NOTE, m.modality)
        assertEquals("MEDIA_ID_001", m.mediaId)
        assertEquals("audio/ogg; codecs=opus", m.mimeType)
        assertNull(m.text)
    }

    @Test
    fun `button reply keeps the button id and the message it answers`() {
        val m = fixture("button_reply").single()
        assertEquals(Modality.BUTTON_REPLY, m.modality)
        assertEquals("confirm:ORDER123", m.replyId)
        assertEquals("Yes", m.text)
        assertEquals("wamid.CONFIRM_PROMPT001", m.replyToWaMessageId)
    }

    @Test
    fun `reply to a product post keeps context id`() {
        val m = fixture("reply_to_product_post").single()
        assertEquals(Modality.TEXT, m.modality)
        assertEquals("wamid.PRODUCT_POST001", m.replyToWaMessageId)
    }

    @Test
    fun `status updates are not messages`() {
        assertTrue(fixture("status_delivered").isEmpty())
    }

    @Test
    fun `business-scoped user id wins over phone when present`() {
        val payload = WebhookPayload(entry = listOf(WebhookEntry(changes = listOf(WebhookChange("messages", WebhookValue(
            metadata = WebhookMetadata(phoneNumberId = "P"),
            contacts = listOf(WebhookContact(waId = null, userId = "GH.BSUID.1", profile = WebhookProfile("Yaw"))),
            messages = listOf(WebhookMessage(id = "wamid.X", fromUserId = "GH.BSUID.1", type = "text", text = TextBody("hi"))),
        ))))))
        val m = normalizer.normalize(payload).single()
        assertEquals("GH.BSUID.1", m.customerUserId)
        assertNull(m.customerPhone)
        assertEquals("Yaw", m.customerName)
    }
}
