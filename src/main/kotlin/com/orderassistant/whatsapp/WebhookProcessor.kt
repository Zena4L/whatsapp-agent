package com.orderassistant.whatsapp

import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.messaging.CustomerRepository
import com.orderassistant.messaging.InboundContext
import com.orderassistant.messaging.InboundMessageHandler
import com.orderassistant.messaging.MessageLogRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * Background worker for stored webhook deliveries (P2.2 in-process queue).
 * Each message is logged once (P2.4); the handler runs until it succeeds once (at-least-once, then never again).
 */
class WebhookProcessor(
    private val events: WebhookEventRepository,
    private val businesses: BusinessRepository,
    private val customers: CustomerRepository,
    private val messages: MessageLogRepository,
    private val normalizer: InboundNormalizer,
    private val handler: InboundMessageHandler,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    @param:Value("\${app.webhooks.max-attempts:5}") private val maxAttempts: Int,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${app.webhooks.poll-interval:500ms}")
    fun poll() {
        while (processNext()) { /* drain */ }
    }

    /** Processes one pending event. Returns false when there was nothing to do. */
    fun processNext(): Boolean {
        val event = tx.execute { events.nextPending(maxAttempts) } ?: return false
        try {
            val payload = mapper.readValue<WebhookPayload>(event.payload)
            for (message in normalizer.normalize(payload)) handleMessage(message)
            events.markDone(event.id)
        } catch (e: Exception) {
            log.error("Webhook event {} failed (attempt {})", event.id, event.attempts + 1, e)
            events.markAttemptFailed(event.id, "${e.javaClass.simpleName}: ${e.message}", maxAttempts)
        }
        return true
    }

    private fun handleMessage(message: NormalizedMessage) {
        val business = businesses.findByPhoneNumberId(message.businessPhoneNumberId)
        if (business == null) {
            log.warn("Message {} for unknown phone number id {}; ignored", message.waMessageId, message.businessPhoneNumberId)
            return
        }
        val (customer, logged) = tx.execute {
            val c = customers.upsert(business.id, message.customerUserId, message.customerPhone, message.customerName)
            c to messages.recordInbound(
                business.id, c.id, message.waMessageId, message.modality.name, message.text,
                message.replyToWaMessageId, mapper.writeValueAsString(message),
            )
        }!!
        if (logged.handled) {
            log.info("Duplicate delivery of {} ignored", message.waMessageId)
            return
        }
        handler.handle(message, InboundContext(business, customer, logged.id))
        messages.markHandled(logged.id)
    }
}
