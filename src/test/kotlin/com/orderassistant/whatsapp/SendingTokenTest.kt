package com.orderassistant.whatsapp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** SEC.8: a number a shop connected never sends with the platform's token. */
class SendingTokenTest {
    private val decrypt: (String) -> String = { "plain:$it" }

    @Test
    fun `a shop's own token is used`() =
        assertEquals("plain:enc", SendingToken.choose("111", ConnectedToken("enc"), "999", decrypt))

    @Test
    fun `a number no shop connected uses the platform token`() =
        assertNull(SendingToken.choose("999", null, "999", decrypt))

    @Test
    fun `the platform's own number may use the platform token even when a shop connected it`() =
        assertNull(SendingToken.choose("999", ConnectedToken(null), "999", decrypt))

    @Test
    fun `any other number connected without a token can't send`() {
        assertThrows<IllegalStateException> { SendingToken.choose("111", ConnectedToken(null), "999", decrypt) }
        assertThrows<IllegalStateException> { SendingToken.choose("111", ConnectedToken(null), "", decrypt) }
    }

    @Test
    fun `a local fake Graph lets a number without a token use the platform token`() {
        assertNull(SendingToken.choose("111", ConnectedToken(null), "", decrypt, localGraph = true))
    }

    @Test
    fun `only a Graph on this machine counts as local`() {
        org.junit.jupiter.api.Assertions.assertTrue(com.orderassistant.whatsapp.WhatsAppProperties(graphBaseUrl = "http://localhost:8099").localGraph)
        org.junit.jupiter.api.Assertions.assertTrue(com.orderassistant.whatsapp.WhatsAppProperties(graphBaseUrl = "http://127.0.0.1:1234").localGraph)
        org.junit.jupiter.api.Assertions.assertFalse(com.orderassistant.whatsapp.WhatsAppProperties().localGraph)
        org.junit.jupiter.api.Assertions.assertFalse(com.orderassistant.whatsapp.WhatsAppProperties(graphBaseUrl = "https://localhost.evil.com").localGraph)
    }
}
