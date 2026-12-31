package com.orderassistant.agent

import com.embabel.agent.api.common.PlannerType
import com.embabel.agent.api.identity.SimpleUser
import com.embabel.agent.api.invocation.UtilityInvocation
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.Identities
import com.embabel.agent.core.ProcessOptions
import com.embabel.chat.AssistantMessage
import com.embabel.chat.UserMessage
import com.orderassistant.messaging.InboundContext
import com.orderassistant.messaging.InboundMessageHandler
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.messaging.botPaused
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopRepository
import com.orderassistant.whatsapp.MessageSender
import com.orderassistant.whatsapp.Modality
import com.orderassistant.whatsapp.NormalizedMessage
import com.orderassistant.whatsapp.WhatsAppClient
import org.slf4j.LoggerFactory

class AgentTurnFailedException(message: String) : RuntimeException(message)

/**
 * P3.1 session routing. Each inbound message gets a fresh Embabel agent process with:
 * - the conversation (id "businessId:customerId"), loaded from message_log by [MessageLogConversationFactory];
 * - a [Turn]: business, customer, shop facts and conversation state, all loaded from the database;
 * - then the trigger: the customer's [UserMessage], or a [ButtonPress].
 * No contextId is used: a business-wide context could carry one customer's objects into another's session
 * (gaps.md #6), and everything a turn needs is loaded explicitly instead.
 */
class AgentRunner(
    private val platform: AgentPlatform,
    private val shops: ShopRepository,
    private val states: ConversationStateRepository,
    private val orders: OrderService,
    private val messages: MessageLogRepository,
    private val client: WhatsAppClient,
    private val conversations: MessageLogConversationFactory,
    private val props: AgentProperties,
    private val customers: com.orderassistant.messaging.CustomerRepository,
) : InboundMessageHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Built on first use: the platform must have loaded every action first. */
    private val agent: Agent by lazy { UtilityInvocation.on(platform).createPlatformAgent() }

    override fun handle(message: NormalizedMessage, context: InboundContext) { runTurn(message, context, client) }

    /**
     * Runs one turn and sends its replies through [sender]: WhatsApp for real customers, a capture for the
     * console test chat (Phase S, S.5). Returns the replies that were sent.
     */
    fun runTurn(message: NormalizedMessage, context: InboundContext, sender: MessageSender): List<AssistantMessage> {
        // Phase I.4: the seller took over this chat, so the bot stays quiet (the message is still logged and shown).
        if (customers.botPaused(context.business.id, context.customer.id)) {
            log.info("Bot paused for customer {}: message {} left for the seller", context.customer.id, message.waMessageId)
            return emptyList()
        }
        val shop = shops.load(context.business)
        val state = states.load(context.business.id, context.customer.id, props.draftMaxAge)
        val turn = Turn(
            context.business, context.customer, message, context.messageLogId, shop, state,
            referredProductCode = referredProduct(message, shop),
        )
        val outbox = WhatsAppOutbox(sender, messages, turn)
        val trigger = trigger(turn, sender) ?: return emptyList()

        val conversationId = MessageLogConversationFactory.conversationId(context.business.id, context.customer.id)
        val conversation = conversations.load(conversationId, props.historyMessages) ?: conversations.create(conversationId)
        val user = SimpleUser(
            id = context.customer.id.toString(), displayName = context.customer.displayName ?: "Customer",
            username = context.customer.waUserId, email = null,
        )
        val process = platform.createAgentProcess(
            agent,
            ProcessOptions(identities = Identities(forUser = user), outputChannel = outbox, plannerType = PlannerType.UTILITY),
            emptyMap(),
        )
        process.bindProtected("conversation", conversation)
        process.addObject(turn)
        if (trigger is UserMessage) conversation.addMessage(trigger)
        process.addObject(trigger)
        val finished = process.run()

        if (finished.status in setOf(AgentProcessStatusCode.FAILED, AgentProcessStatusCode.KILLED, AgentProcessStatusCode.TERMINATED)) {
            throw AgentTurnFailedException("Agent process ${finished.id} ended ${finished.status}: ${finished.failureInfo}")
        }
        if (outbox.replies.isEmpty()) {
            log.error("No reply chosen for {} (process {} status {})", message.waMessageId, finished.id, finished.status)
            return emptyList()
        }
        val sent = outbox.replies
        outbox.flush()
        return sent
    }

    /** What starts the turn. Null means nothing to answer (a reaction or an unsupported message type). */
    private fun trigger(turn: Turn, sender: MessageSender): Any? {
        val message = turn.message
        ButtonPress.parse(message.replyId)?.let { return it }
        val text = message.text?.trim()
        if (text.isNullOrEmpty()) {
            if (message.modality == Modality.VOICE_NOTE || message.modality == Modality.AUDIO) {
                // Voice notes are understood from Phase 4. Until then, say so rather than ignore the customer.
                WhatsAppOutbox(sender, messages, turn).apply {
                    add(TextReply("Sorry, I can't listen to voice notes yet. Please type your order and I'll help right away."))
                    flush()
                }
            }
            return null
        }
        // Typing "yes" after a proposal means the same as tapping "Yes, confirm".
        if (message.modality == Modality.TEXT && turn.state.asked == null && affirmative.matches(text)) {
            orders.pendingOrder(turn.business.id, turn.customer.id)?.let { return ButtonPress(ButtonPress.Kind.CONFIRM, it.id) }
        }
        return UserMessage(text)
    }

    /**
     * P3.5 "this one": the product the customer is replying about. Either a WhatsApp catalog product
     * (referred_product) or one of our own messages that was about a single product.
     */
    private fun referredProduct(message: NormalizedMessage, shop: ShopContext): String? {
        message.referredProductId?.let { retailerId ->
            shop.products.firstOrNull { it.waRetailerId == retailerId }?.let { return it.code }
        }
        val replyTo = message.replyToWaMessageId ?: return null
        val productId = messages.productOfOutbound(shop.business.id, replyTo) ?: return null
        return shop.product(productId)?.code
    }

    private companion object {
        val affirmative = Regex(
            "(yes|yes please|yeah|yep|yh|ok|okay|ok confirm|confirm|confirmed|sure|go ahead|correct|that's right|sharp|aane|ɛyɛ|eye)[.!👍 ]*",
            RegexOption.IGNORE_CASE,
        )
    }
}
