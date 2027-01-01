package com.orderassistant.agent

import com.orderassistant.console.VoiceForm
import com.orderassistant.domain.Business
import com.orderassistant.domain.OrderStatus
import com.orderassistant.shop.BotVoice
import com.orderassistant.shop.ConfirmResult
import com.orderassistant.shop.EmojiLevel
import com.orderassistant.shop.MessageKey
import com.orderassistant.shop.Messages
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopRepository
import com.orderassistant.shop.Tone
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Phase C.5: the seller's voice and own wording, filled in code. */
class MessagesTest {
    private val biz = Business(UUID.randomUUID(), "Ama's Closet", "PN")
    private val shop = ShopContext(biz, null, null, emptyList(), emptyList())
    private val order = OrderView(
        UUID.randomUUID(), OrderStatus.CONFIRMED, "Madina", null, 2500, 12500, false, Instant.now(),
        listOf(OrderLineView("Dress", "red", 1, 10000, null)), 0,
    )
    private fun confirmed(s: ShopContext) = ReplyComposer(s).confirmResult(ConfirmResult.Confirmed(order)).content

    @Test
    fun `templates can't carry their own amounts, payment numbers or paid claims (SEC_8)`() {
        MessageKey.entries.forEach { assertNull(Messages.problem(it, it.default), "default of $it") }
        assertTrue(Messages.problem(MessageKey.CONFIRMED, "Thanks! Total: GHS 50 {total}{payment}")!!.contains("amounts"))
        assertTrue(Messages.problem(MessageKey.CONFIRMED, "Pay {total} to 024 123 4567 please{payment}")!!.contains("MoMo"))
        assertTrue(Messages.problem(MessageKey.CONFIRMED, "Payment received for {total}, thanks!{payment}")!!.contains("payment was received"))
        assertNull(Messages.problem(MessageKey.PAYMENT_RECEIVED, "{shop} has received {amount}. {left} Payment received, thanks!"))
        assertNull(Messages.problem(MessageKey.CONFIRMED, "Thanks! Your total is {total}.{payment} We deliver in 2 days."), "small numbers are fine")
    }

    @Test
    fun `defaults are unchanged when the seller has set nothing`() {
        assertEquals("Hi! I'm the order assistant for Ama's Closet. I can help you order, check prices and stock, or check on an order. What would you like?",
            ReplyComposer(shop).greet().content)
        assertEquals("Your order is confirmed ✅ Total: GHS 125. Ama's Closet will send you payment details shortly. Thank you!", confirmed(shop))
    }

    @Test
    fun `the seller's wording is used, with amounts still filled in from the order`() {
        val s = shop.copy(messages = mapOf(MessageKey.CONFIRMED to "Medaase! {total} it is.{payment}", MessageKey.GREETING to "Akwaaba to {shop}!"))
        assertEquals("Medaase! GHS 125 it is. Ama's Closet will send you payment details shortly.", confirmed(s))
        assertEquals("Akwaaba to Ama's Closet!", ReplyComposer(s).greet().content)
        assertEquals("Here is your order:", ReplyComposer(shop).proposal(order).content.lines().first())
    }

    @Test
    fun `bot name, sign-off and no emoji change the default messages`() {
        val s = shop.copy(voice = BotVoice(botName = "Ama", emoji = EmojiLevel.NONE, signOff = "– Ama"))
        assertTrue(ReplyComposer(s).greet().content.startsWith("Hi! I'm Ama, the assistant for Ama's Closet."))
        assertEquals("Your order is confirmed. Total: GHS 125. Ama's Closet will send you payment details shortly. Thank you! – Ama", confirmed(s))
        val address = ReplyComposer(s).clarify(Missing.Location).reply.content
        assertTrue(address.endsWith("or send your location."), address)
    }

    @Test
    fun `saving is refused without the placeholders a message needs, or with unknown ones`() {
        assertNull(Messages.problem(MessageKey.CONFIRMED, "Done! {total}.{payment}"))
        assertEquals("Keep {payment}: it's filled in from your shop's records, so the customer sees the right payment.",
            Messages.problem(MessageKey.CONFIRMED, "Done! {total}."))
        assertTrue(Messages.problem(MessageKey.GREETING, "Hi {name}!")!!.startsWith("{name} isn't something this message can fill in. You can use: {bot}, {shop}."))
        assertEquals("Write the message, or reset it to the default.", Messages.problem(MessageKey.GREETING, "  "))
        assertTrue(Messages.problem(MessageKey.GREETING, "x".repeat(601))!!.startsWith("Keep it under"))
        assertTrue(Messages.problem(MessageKey.GREETING, "Hi {shop")!!.contains("unmatched"))
        MessageKey.entries.forEach { assertNull(Messages.problem(it, it.default), "${it.name}'s default is valid") }
    }

    @Test
    fun `the preview fills sample values and adds the sign-off to confirmations`() {
        val voice = BotVoice(signOff = "– Ama")
        assertEquals("Paid GHS 100. GHS 190 is left to pay.", Messages.preview(MessageKey.PAYMENT_RECEIVED, "Paid {amount}. {left}", "Ama's Closet", voice))
        assertTrue(Messages.preview(MessageKey.CONFIRMED, null, "Ama's Closet", voice).endsWith("Thank you! – Ama"))
    }

    @Test
    fun `stored wording skips unknown keys, and the voice form checks its fields`() {
        val w = ShopRepository.wording("""{"botName":"Ama","tone":"PLAYFUL"}""", """{"GREETING":"Hi!","GONE_KEY":"x"}""")
        assertEquals("Ama", w.voice.botName)
        assertEquals(Tone.PLAYFUL, w.voice.tone)
        assertEquals(mapOf(MessageKey.GREETING to "Hi!"), w.messages)
        assertEquals(BotVoice(), ShopRepository.wording("{}", "{}").voice)
        val ok = mapOf("tone" to "POLITE", "emoji" to "NONE", "language" to "MATCH", "bot_name" to " Ama ")
        assertEquals("Ama", VoiceForm.parse(ok).getOrThrow().botName)
        assertTrue(VoiceForm.parse(ok + ("bot_name" to "x".repeat(31))).isFailure)
        assertTrue(VoiceForm.parse(ok - "tone").isFailure)
    }
}
