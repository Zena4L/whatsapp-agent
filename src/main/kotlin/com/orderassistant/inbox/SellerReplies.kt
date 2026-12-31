package com.orderassistant.inbox

import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.whatsapp.MessageSender
import com.orderassistant.whatsapp.ReplyButton
import com.orderassistant.whatsapp.WhatsAppAccountRepository
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** WhatsApp's customer-service window: free-form messages only within 24 hours of the customer's last message. */
object CustomerServiceWindow {
    val LENGTH: Duration = Duration.ofHours(24)

    fun closesAt(lastInbound: Instant?): Instant? = lastInbound?.plus(LENGTH)
    fun isOpen(lastInbound: Instant?, now: Instant = Instant.now()): Boolean = closesAt(lastInbound)?.isAfter(now) == true

    /** "23 h 49 min", "12 min" or null when closed. */
    fun timeLeft(lastInbound: Instant?, now: Instant = Instant.now()): String? {
        val left = Duration.between(now, closesAt(lastInbound) ?: return null)
        if (left.isNegative || left.isZero) return null
        val h = left.toHours()
        val m = left.toMinutesPart()
        return if (h > 0) "$h h $m min" else "${maxOf(m, 1)} min"
    }
}

sealed interface SendResult {
    data object Sent : SendResult
    data object WindowClosed : SendResult
    data object NotConnected : SendResult
    data object Empty : SendResult
    data object NoCustomer : SendResult
    data class Failed(val reason: String) : SendResult
}

/**
 * Phase I.4: the seller writes to a customer from the console. Only inside the 24-hour window, through the shop's
 * own WhatsApp number and token, logged as sent by the seller. Replying keeps the chat taken over for another 24 h.
 */
@Service
@Profile("!eval")
class SellerReplies(
    private val inbox: InboxRepository,
    private val businesses: BusinessRepository,
    private val accounts: WhatsAppAccountRepository,
    private val messages: MessageLogRepository,
    private val sender: MessageSender,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PreAuthorize("hasAuthority('CHAT_REPLY') and @tenant.owns(#businessId)")
    fun send(businessId: UUID, customerId: UUID, sellerUserId: UUID, text: String, now: Instant = Instant.now()): SendResult =
        deliver(businessId, customerId, sellerUserId, text, "SELLER", null, now).also {
            // The message is already with the customer: a failure here must not turn into an error that makes the
            // seller send it again.
            if (it == SendResult.Sent) afterSend("keep the chat taken over", customerId) { inbox.pause(businessId, customerId, now.plus(InboxRepository.TAKEOVER)) }
        }

    /**
     * Phase I.5: a message written by [com.orderassistant.agent.ReplyComposer] after the seller changed an order
     * ("on its way", "payment received"). Same window rule; logged as SYSTEM; the bot keeps the chat.
     */
    @PreAuthorize("hasAuthority('ORDER_MANAGE') and @tenant.owns(#businessId)")
    fun notify(businessId: UUID, customerId: UUID, sellerUserId: UUID, text: String, orderId: UUID, now: Instant = Instant.now()): SendResult =
        deliver(businessId, customerId, sellerUserId, text, "SYSTEM", orderId, now)

    /**
     * Phase I.7: reminds a customer about a price they haven't confirmed, with the same Confirm / Change buttons as
     * the proposal, so the bot handles the tap. Same window rule; logged as SYSTEM; the bot keeps the chat.
     */
    @PreAuthorize("hasAuthority('ORDER_MANAGE') and @tenant.owns(#businessId)")
    fun followUp(businessId: UUID, customerId: UUID, sellerUserId: UUID, text: String, buttons: List<ReplyButton>, orderId: UUID,
                 now: Instant = Instant.now()): SendResult =
        deliver(businessId, customerId, sellerUserId, text, "SYSTEM", orderId, now, buttons)

    private fun deliver(businessId: UUID, customerId: UUID, sellerUserId: UUID, text: String, sentBy: String, orderId: UUID?, now: Instant,
                        buttons: List<ReplyButton> = emptyList()): SendResult {
        val body = text.trim().take(MAX_LENGTH)
        if (body.isEmpty()) return SendResult.Empty
        val customer = inbox.customer(businessId, customerId) ?: return SendResult.NoCustomer
        if (!CustomerServiceWindow.isOpen(customer.lastInboundAt, now)) return SendResult.WindowClosed
        val phoneNumberId = businesses.findById(businessId)?.whatsappPhoneNumberId ?: accounts.find(businessId)?.phoneNumberId
            ?: return SendResult.NotConnected
        val wamid = try {
            if (buttons.isEmpty()) sender.sendText(phoneNumberId, customer.waUserId, body, null)
            else sender.sendButtons(phoneNumberId, customer.waUserId, body, buttons)
        } catch (e: Exception) {
            log.warn("Message to customer {} failed: {}", customerId, e.message)
            return SendResult.Failed("WhatsApp didn't take the message. Try again in a moment.")
        }
        afterSend("log message $wamid", customerId) {
            messages.recordOutbound(businessId, customerId, wamid, if (buttons.isEmpty()) "TEXT" else "BUTTONS", body, null, orderId = orderId, sentBy = sentBy, sellerUserId = sellerUserId)
        }
        return SendResult.Sent
    }

    private inline fun afterSend(what: String, customerId: UUID, block: () -> Unit) {
        try { block() } catch (e: Exception) { log.error("Sent to customer {} but could not {}", customerId, what, e) }
    }

    companion object {
        /** WhatsApp's limit for a text body. */
        const val MAX_LENGTH = 4096
    }
}
