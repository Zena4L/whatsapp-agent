package com.orderassistant.console

import com.orderassistant.agent.AgentRunner
import com.orderassistant.sql.isVoice
import com.orderassistant.sql.VOICE_MODALITIES
import com.orderassistant.domain.Business
import com.orderassistant.domain.Customer
import com.orderassistant.listening.Heard
import com.orderassistant.listening.VoiceNotes
import com.orderassistant.messaging.CustomerRepository
import com.orderassistant.messaging.InboundContext
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopRepository
import com.orderassistant.whatsapp.ListSection
import com.orderassistant.whatsapp.MessageSender
import com.orderassistant.whatsapp.Modality
import com.orderassistant.whatsapp.NormalizedMessage
import com.orderassistant.whatsapp.ReplyButton
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import com.orderassistant.security.TenantContext
import java.time.Instant
import java.util.UUID

/** A reply the agent would have sent on WhatsApp, kept for the console instead. */
data class CapturedReply(val text: String, val buttons: List<ReplyButton> = emptyList(), val listLabel: String? = null, val sections: List<ListSection> = emptyList())

/** One line of the test chat as stored in message_log. [voice]: a voice note, [text] being what was heard. */
data class ChatLine(val fromCustomer: Boolean, val text: String, val at: Instant, val voice: Boolean = false)

/** [heard] is set for a voice note: the transcript (null if nothing usable) and how long listening took. */
data class TestTurnResult(
    val replies: List<CapturedReply>, val testOrderConfirmed: Boolean, val heard: Heard? = null,
    /** Phase C.7: what the assistant made of a photo; null when photos are off or it wasn't a photo. */
    val seen: com.orderassistant.photos.PhotoMatch? = null,
)

/** [MessageSender] for the test chat: nothing goes to WhatsApp. */
class CaptureSender : MessageSender {
    val captured = mutableListOf<CapturedReply>()
    private fun id() = "console:${UUID.randomUUID()}"

    override fun sendText(phoneNumberId: String, to: String, body: String, replyTo: String?): String { captured += CapturedReply(body); return id() }
    override fun sendButtons(phoneNumberId: String, to: String, body: String, buttons: List<ReplyButton>): String { captured += CapturedReply(body, buttons); return id() }
    override fun sendList(phoneNumberId: String, to: String, body: String, buttonLabel: String, sections: List<ListSection>): String {
        captured += CapturedReply(body, listLabel = buttonLabel, sections = sections); return id()
    }
    override fun sendBodyTemplate(phoneNumberId: String, to: String, name: String, language: String, params: List<String>): String {
        captured += CapturedReply("[template $name] ${params.joinToString(" | ")}"); return id()
    }
}

/**
 * Phase S, S.5: the seller chats with their own agent as a customer would. It is the real agent (same planner,
 * prompts and guardrails), with replies captured instead of sent. A confirmed test order is cancelled and its
 * stock released right after the turn, and records that the shop has been tested (a go-live requirement).
 */
@Service
@Profile("!eval")
class TestChatService(
    private val customers: CustomerRepository,
    private val messages: MessageLogRepository,
    private val orders: OrderService,
    private val admin: ShopAdminRepository,
    private val agentRunner: ObjectProvider<AgentRunner>,
    private val jdbc: JdbcClient,
    private val voice: VoiceNotes,
    private val shops: ShopRepository,
    private val photos: com.orderassistant.photos.CustomerPhotos,
    private val agentProps: com.orderassistant.agent.AgentProperties,
    private val billing: com.orderassistant.billing.BillingService,
) {
    /** SEC.8: test-chat turns per seller, so one browser tab can't keep the shared models busy. */
    private val limiter = com.orderassistant.security.RateLimiter()

    /** The "give me a moment" reply when this seller sent too many test messages in the last minute, else null. */
    private fun busy(business: Business, sellerId: UUID): TestTurnResult? {
        if (limiter.tryAcquire("testchat:$sellerId", agentProps.testChatTurnsPerMinute, java.time.Duration.ofMinutes(1))) return null
        val text = TenantContext.asAgent(business.id) { com.orderassistant.agent.ReplyComposer(shops.load(business)).busy().content }
        return TestTurnResult(listOf(CapturedReply(text)), false)
    }

    @Transactional(readOnly = true)
    fun history(businessId: UUID, sellerId: UUID, limit: Int = 40): List<ChatLine> =
        jdbc.sql(
            """
            SELECT * FROM (
                SELECT m.direction, m.modality, coalesce(m.text, '') AS text, m.sent_at FROM message_log m JOIN customer c ON c.id = m.customer_id
                WHERE m.business_id = :b AND c.wa_user_id = :u AND (m.text IS NOT NULL OR m.modality IN (:voice))
                ORDER BY m.sent_at DESC, m.direction DESC LIMIT :n
            ) t ORDER BY sent_at, direction
            """.trimIndent(),
        ).param("b", businessId).param("u", waUserId(sellerId)).param("n", limit).param("voice", VOICE_MODALITIES)
            .query { rs, _ ->
                ChatLine(rs.getString("direction") == "IN", rs.getString("text"), rs.getTimestamp("sent_at").toInstant(),
                    voice = isVoice(rs.getString("modality")))
            }
            .list()

    /** Runs one customer turn: [text] typed, or a button / list row tapped ([replyId] with its [text] title). */
    fun send(business: Business, sellerId: UUID, text: String, replyId: String? = null): TestTurnResult {
        busy(business, sellerId)?.let { return it }
        val customer = testCustomer(business.id, sellerId)
        val waMessageId = "console-in:${UUID.randomUUID()}"
        val modality = if (replyId != null) Modality.BUTTON_REPLY else Modality.TEXT
        val logged = messages.recordInbound(business.id, customer.id, waMessageId, modality.name, text, null, null)
        return run(business, customer, logged.id, message(business, customer, waMessageId, modality, text, replyId))
    }

    /**
     * P4.1: a voice note recorded in the browser. It is listened to here (the same listener and vocabulary hint
     * as a WhatsApp voice note), then the turn runs on the transcript. Nothing usable heard: the agent gives the
     * reply a customer would get. The listener being down is thrown, so the page says the assistant couldn't answer.
     */
    fun sendVoice(business: Business, sellerId: UUID, audio: ByteArray, mimeType: String?): TestTurnResult {
        busy(business, sellerId)?.let { return it }
        val customer = testCustomer(business.id, sellerId)
        val waMessageId = "console-in:${UUID.randomUUID()}"
        val logged = messages.recordInbound(business.id, customer.id, waMessageId, Modality.VOICE_NOTE.name, null, null, null)
        val (hint, allowed) = TenantContext.asAgent(business.id) {
            val shop = shops.load(business)
            // P9.5a: the same voice rule as WhatsApp: the plan has voice and the seller's switch is on.
            VoiceNotes.hint(shop) to billing.voiceAllowed(business.id, shop.rules)
        }
        val heard = try {
            voice.hear(business.id, logged.id, "console:${UUID.randomUUID()}", mimeType, audio, hint, allowed)
        } catch (e: Exception) {
            messages.markHandled(logged.id)
            throw e
        }
        val message = message(business, customer, waMessageId, Modality.VOICE_NOTE, heard.transcript, null).copy(mimeType = mimeType)
        return run(business, customer, logged.id, message, heard).copy(heard = heard)
    }

    /**
     * Phase C.7: a photo sent from the test chat, with an optional caption. It is matched here (the same model and
     * product photos as a WhatsApp photo), then the turn runs with the match.
     */
    fun sendPhoto(business: Business, sellerId: UUID, image: ByteArray, caption: String?): TestTurnResult {
        busy(business, sellerId)?.let { return it }
        val customer = testCustomer(business.id, sellerId)
        val waMessageId = "console-in:${UUID.randomUUID()}"
        val said = caption?.trim()?.take(1000)?.ifEmpty { null }
        val logged = messages.recordInbound(business.id, customer.id, waMessageId, Modality.IMAGE.name, said, null, null)
        val seen = try {
            if (!photos.enabled) null
            else TenantContext.asAgent(business.id) {
                val shop = shops.load(business)
                // P9.5a: the seller's photo switch.
                if (billing.photosAllowed(shop.rules)) photos.match(shop, logged.id, image, said) else null
            }
        } catch (e: Exception) {
            messages.markHandled(logged.id)
            throw e
        }
        val message = message(business, customer, waMessageId, Modality.IMAGE, said, null)
        return run(business, customer, logged.id, message, seen = seen).copy(seen = seen)
    }

    private fun message(business: Business, customer: Customer, waMessageId: String, modality: Modality, text: String?, replyId: String?) =
        NormalizedMessage(
            businessPhoneNumberId = business.whatsappPhoneNumberId ?: "console", waMessageId = waMessageId,
            customerUserId = customer.waUserId, customerPhone = null, customerName = customer.displayName,
            timestamp = Instant.now(), modality = modality, text = text?.take(agentProps.maxCustomerText), replyId = replyId, rawType = "console",
        )

    private fun run(
        business: Business, customer: Customer, loggedId: UUID, message: NormalizedMessage, heard: Heard? = null,
        seen: com.orderassistant.photos.PhotoMatch? = null,
    ): TestTurnResult {
        val sender = CaptureSender()
        var confirmed = false
        try {
            // The turn runs as the shop's agent, with an agent's permissions only, like a real WhatsApp turn.
            TenantContext.asAgent(business.id) {
                agentRunner.getObject().runTurn(message, InboundContext(business, customer, loggedId), sender, heard, seen, limited = false)
            }
        } finally {
            messages.markHandled(loggedId)
            // Even when the turn failed after confirming: a hidden test order must never keep real stock reserved.
            confirmed = orders.cancelConfirmedAndRelease(business.id, customer.id) > 0
            if (confirmed) admin.markTestOrderConfirmed(business.id)
        }
        return TestTurnResult(sender.captured, confirmed)
    }

    /** Starts a fresh conversation: the old test customer is set aside (its rows stay for past orders). */
    @Transactional
    fun reset(businessId: UUID, sellerId: UUID) {
        jdbc.sql("UPDATE customer SET wa_user_id = wa_user_id || ':' || :t WHERE business_id = :b AND wa_user_id = :u AND is_test")
            .param("t", System.currentTimeMillis().toString()).param("b", businessId).param("u", waUserId(sellerId)).update()
    }

    private fun testCustomer(businessId: UUID, sellerId: UUID): Customer =
        customers.upsert(businessId, waUserId(sellerId), null, "Test customer", isTest = true)

    private fun waUserId(sellerId: UUID) = "console-test-$sellerId"
}
