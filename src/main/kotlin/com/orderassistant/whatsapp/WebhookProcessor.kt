package com.orderassistant.whatsapp

import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.messaging.CustomerRepository
import com.orderassistant.messaging.InboundContext
import com.orderassistant.messaging.InboundMessageHandler
import com.orderassistant.messaging.MessageLogRepository
import org.slf4j.LoggerFactory
import com.orderassistant.security.TenantContext
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * Background worker for stored webhook deliveries (P2.2 in-process queue).
 * Each message is logged once (P2.4); the handler runs until it succeeds once (at-least-once, then never again).
 *
 * Safe with several workers: an event is claimed with a lease ([WebhookEventRepository.claimNext]) and each
 * inbound message is claimed before its handler runs ([MessageLogRepository.claim]). Failed events wait with
 * exponential backoff before the next attempt.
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
    private val settings: WebhookProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${app.webhooks.poll-interval:500ms}")
    fun poll() {
        while (processNext()) { /* drain */ }
    }

    /** Processes one pending event. Returns false when there was nothing to do. */
    fun processNext(): Boolean {
        val event = events.claimNext(settings.maxAttempts, settings.lease) ?: return false
        try {
            val payload = mapper.readValue<WebhookPayload>(event.payload)
            for (message in normalizer.normalize(payload)) handleMessage(message)
            events.markDone(event.id)
        } catch (e: Exception) {
            val attempt = event.attempts
            val gaveUp = events.markAttemptFailed(event.id, "${e.javaClass.simpleName}: ${e.message}", settings.maxAttempts, settings.retryBackoff)
            if (gaveUp) {
                log.error("Webhook event {} FAILED after {} attempts; it will not be retried. Inspect webhook_event.last_error.", event.id, attempt, e)
            } else {
                log.warn("Webhook event {} failed (attempt {}/{}); will retry with backoff", event.id, attempt, settings.maxAttempts, e)
            }
        }
        return true
    }

    private fun handleMessage(message: NormalizedMessage) {
        val business = businesses.findByPhoneNumberId(message.businessPhoneNumberId)
        if (business == null) {
            log.warn("Message {} for unknown phone number id {}; ignored", message.waMessageId, message.businessPhoneNumberId)
            return
        }
        // Everything from here on is one shop's work, done as that shop's agent (Phase SEC): the database only
        // shows this shop's rows and the agent may only do what an assistant may do.
        TenantContext.asAgent(business.id) { handleForBusiness(message, business) }
    }

    private fun handleForBusiness(message: NormalizedMessage, business: com.orderassistant.domain.Business) {
        val (customer, logged) = tx.execute {
            val c = customers.upsert(business.id, message.customerUserId, message.customerPhone, message.customerName)
            c to messages.recordInbound(
                business.id, c.id, message.waMessageId, message.modality.name, message.text,
                message.replyToWaMessageId, mapper.writeValueAsString(message), message.timestamp,
            )
        }!!
        if (logged.handled) {
            log.info("Duplicate delivery of {} ignored", message.waMessageId)
            return
        }
        if (!messages.claim(logged.id, settings.lease)) {
            log.info("Message {} is being handled by another worker; skipped", message.waMessageId)
            return
        }
        try {
            handler.handle(message, InboundContext(business, customer, logged.id))
        } catch (e: WhatsAppDeliveryUnknownException) {
            // The reply may already have reached the customer. Retrying could send it twice, so give up on this one.
            log.error("Reply to {} may or may not have been delivered; not retrying to avoid a duplicate", message.waMessageId, e)
        } catch (e: Exception) {
            messages.release(logged.id)
            throw e
        }
        // The reply has gone out. If recording that fails, retrying the event would answer the customer twice; the
        // claim's lease keeps other workers off this message, so log it and move on.
        try {
            messages.markHandled(logged.id)
        } catch (e: Exception) {
            log.error("Message {} was answered but could not be marked handled", message.waMessageId, e)
        }
    }
}
