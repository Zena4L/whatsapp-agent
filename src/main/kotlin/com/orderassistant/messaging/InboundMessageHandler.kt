package com.orderassistant.messaging

import com.orderassistant.domain.Business
import com.orderassistant.domain.Customer
import com.orderassistant.whatsapp.NormalizedMessage
import com.orderassistant.whatsapp.WhatsAppClient
import org.slf4j.LoggerFactory
import java.util.UUID

data class InboundContext(val business: Business, val customer: Customer, val messageLogId: UUID)

/** What happens to a new inbound message. Phase 3 replaces the echo with the Embabel agent. */
fun interface InboundMessageHandler {
    fun handle(message: NormalizedMessage, context: InboundContext)
}

/** Gate 2 check: replies "You said: ..." (app.whatsapp.echo-enabled=true). */
class EchoHandler(private val client: WhatsAppClient, private val messages: MessageLogRepository) : InboundMessageHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(message: NormalizedMessage, context: InboundContext) {
        val to = message.customerPhone ?: message.customerUserId
        val reply = "You said: " + (message.text ?: "[${message.modality.name.lowercase()}]")
        val wamid = client.sendText(message.businessPhoneNumberId, to, reply, replyTo = message.waMessageId)
        // The reply is already sent: a failure to log it must not make the event retry and send it again.
        // Phase 3 should record the reply in an outbox before sending instead.
        runCatching { messages.recordOutbound(context.business.id, context.customer.id, wamid, "TEXT", reply, message.waMessageId) }
            .onFailure { log.error("Reply {} sent but not logged", wamid, it) }
    }
}

/** Default until the agent exists: log and do nothing. */
class LoggingHandler : InboundMessageHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override fun handle(message: NormalizedMessage, context: InboundContext) {
        log.info("Inbound {} from customer {} for {} (no handler yet)", message.modality, context.customer.id, context.business.name)
    }
}
