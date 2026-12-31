package com.orderassistant.agent

import com.embabel.agent.api.channel.MessageOutputChannelEvent
import com.embabel.agent.api.channel.OutputChannel
import com.embabel.agent.api.channel.OutputChannelEvent
import com.embabel.chat.AssistantMessage
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.whatsapp.ListSection
import com.orderassistant.whatsapp.ReplyButton
import com.orderassistant.whatsapp.WhatsAppClient
import org.slf4j.LoggerFactory
import java.util.UUID

/** What a reply was about, for "this one" replies (P3.5) and the seller view. */
data class ReplyTopic(val productId: UUID? = null, val orderId: UUID? = null)

/** A reply with 1-3 quick-reply buttons (e.g. confirm / change). */
class ButtonsReply(text: String, val buttons: List<ReplyButton>, val topic: ReplyTopic = ReplyTopic()) : AssistantMessage(text)

/** A reply with a tap-to-choose list (clarifying questions: sizes, colours, delivery areas). */
class ListReply(text: String, val buttonLabel: String, val sections: List<ListSection>, val topic: ReplyTopic = ReplyTopic()) : AssistantMessage(text)

/** A plain text reply. */
class TextReply(text: String, val topic: ReplyTopic = ReplyTopic()) : AssistantMessage(text)

/**
 * P3.2: the agent's [OutputChannel] for one turn. It only collects replies while the agent runs; [flush] sends
 * them after the run has finished. Sends therefore never happen inside an Embabel action, so an action that is
 * retried, or a run that fails half-way, can't send a reply twice (a failed run sends nothing and the event retries).
 */
class WhatsAppOutbox(
    private val client: WhatsAppClient,
    private val messages: MessageLogRepository,
    private val turn: Turn,
) : OutputChannel {
    private val log = LoggerFactory.getLogger(javaClass)
    private val pending = mutableListOf<AssistantMessage>()

    val replies: List<AssistantMessage> get() = pending.toList()

    override fun send(event: OutputChannelEvent) {
        if (event is MessageOutputChannelEvent) {
            (event.message as? AssistantMessage)?.let { pending += it }
        } else {
            log.debug("Agent event for {}: {}", turn.message.waMessageId, event)
        }
    }

    /** Queues a reply produced outside the agent run. */
    fun add(reply: AssistantMessage) { pending += reply }

    /** Sends the collected replies in order and logs each one. */
    fun flush() {
        val phoneNumberId = turn.message.businessPhoneNumberId
        val to = turn.message.customerPhone ?: turn.message.customerUserId
        for (reply in pending) {
            val (wamid, modality, topic) = when (reply) {
                is ButtonsReply -> Triple(client.sendButtons(phoneNumberId, to, reply.content, reply.buttons), "BUTTONS", reply.topic)
                is ListReply -> Triple(client.sendList(phoneNumberId, to, reply.content, reply.buttonLabel, reply.sections), "LIST", reply.topic)
                is TextReply -> Triple(client.sendText(phoneNumberId, to, reply.content), "TEXT", reply.topic)
                else -> Triple(client.sendText(phoneNumberId, to, reply.content), "TEXT", ReplyTopic())
            }
            // Already sent: a logging failure must not make the event retry and send it again.
            runCatching {
                messages.recordOutbound(
                    turn.business.id, turn.customer.id, wamid, modality, reply.content, null,
                    productId = topic.productId, orderId = topic.orderId,
                )
            }.onFailure { log.error("Reply {} sent but not logged", wamid, it) }
        }
        pending.clear()
    }
}
