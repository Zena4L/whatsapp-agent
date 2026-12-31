package com.orderassistant.console

import com.orderassistant.agent.AgentRunner
import com.orderassistant.domain.Business
import com.orderassistant.domain.Customer
import com.orderassistant.messaging.CustomerRepository
import com.orderassistant.messaging.InboundContext
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.shop.OrderService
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

/** One line of the test chat as stored in message_log. */
data class ChatLine(val fromCustomer: Boolean, val text: String, val at: Instant)

data class TestTurnResult(val replies: List<CapturedReply>, val testOrderConfirmed: Boolean)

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
) {
    @Transactional(readOnly = true)
    fun history(businessId: UUID, sellerId: UUID, limit: Int = 40): List<ChatLine> =
        jdbc.sql(
            """
            SELECT * FROM (
                SELECT m.direction, m.text, m.sent_at FROM message_log m JOIN customer c ON c.id = m.customer_id
                WHERE m.business_id = :b AND c.wa_user_id = :u AND m.text IS NOT NULL
                ORDER BY m.sent_at DESC, m.direction DESC LIMIT :n
            ) t ORDER BY sent_at, direction
            """.trimIndent(),
        ).param("b", businessId).param("u", waUserId(sellerId)).param("n", limit)
            .query { rs, _ -> ChatLine(rs.getString("direction") == "IN", rs.getString("text"), rs.getTimestamp("sent_at").toInstant()) }
            .list()

    /** Runs one customer turn: [text] typed, or a button / list row tapped ([replyId] with its [text] title). */
    fun send(business: Business, sellerId: UUID, text: String, replyId: String? = null): TestTurnResult {
        val customer = testCustomer(business.id, sellerId)
        val waMessageId = "console-in:${UUID.randomUUID()}"
        val modality = if (replyId != null) Modality.BUTTON_REPLY else Modality.TEXT
        val logged = messages.recordInbound(business.id, customer.id, waMessageId, modality.name, text, null, null)
        val message = NormalizedMessage(
            businessPhoneNumberId = business.whatsappPhoneNumberId ?: "console", waMessageId = waMessageId,
            customerUserId = customer.waUserId, customerPhone = null, customerName = customer.displayName,
            timestamp = Instant.now(), modality = modality, text = text, replyId = replyId, rawType = "console",
        )
        val sender = CaptureSender()
        try {
            // The turn runs as the shop's agent, with an agent's permissions only, like a real WhatsApp turn.
            TenantContext.asAgent(business.id) {
                agentRunner.getObject().runTurn(message, InboundContext(business, customer, logged.id), sender)
            }
        } finally {
            messages.markHandled(logged.id)
        }
        val confirmed = orders.cancelConfirmedAndRelease(business.id, customer.id) > 0
        if (confirmed) admin.markTestOrderConfirmed(business.id)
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
