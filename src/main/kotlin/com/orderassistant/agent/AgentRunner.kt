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
import com.orderassistant.listening.Heard
import com.orderassistant.listening.VoiceNotes
import com.orderassistant.listening.VoiceProblem
import com.orderassistant.listening.VoiceUnavailableException
import com.orderassistant.sql.isVoice
import com.orderassistant.messaging.InboundContext
import com.orderassistant.messaging.InboundMessageHandler
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.messaging.botPaused
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopRepository
import com.orderassistant.whatsapp.MediaTooLargeException
import com.orderassistant.whatsapp.MessageSender
import com.orderassistant.whatsapp.Modality
import com.orderassistant.whatsapp.NormalizedMessage
import com.orderassistant.whatsapp.WhatsAppClient
import org.slf4j.LoggerFactory
import java.time.Duration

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
    /** P4.1: listens to voice notes; null in tests that don't need it. */
    private val voice: VoiceNotes? = null,
    /** Phase C.7: matches customers' photos to products; null in tests that don't need it. */
    private val photos: com.orderassistant.photos.CustomerPhotos? = null,
    /** SEC.8: per-customer and per-shop turn limits. */
    private val limiter: com.orderassistant.security.RateLimiter = com.orderassistant.security.RateLimiter(),
    /** P9.5a: plan limits, voice per plan and usage metering; null in tests that don't need it. */
    private val billing: com.orderassistant.billing.BillingService? = null,
    /** P9.5a: opens the handoff when the plan stops the assistant. */
    private val handoffs: HandoffRepository? = null,
) : InboundMessageHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Built on first use: the platform must have loaded every action first. */
    private val agent: Agent by lazy { UtilityInvocation.on(platform).createPlatformAgent() }

    override fun handle(message: NormalizedMessage, context: InboundContext) { runTurn(message, context, client) }

    /**
     * Runs one turn and sends its replies through [sender]: WhatsApp for real customers, a capture for the
     * console test chat (Phase S, S.5). Returns the replies that were sent.
     */
    fun runTurn(
        message: NormalizedMessage, context: InboundContext, sender: MessageSender, heard: Heard? = null,
        seen: com.orderassistant.photos.PhotoMatch? = null,
        /** The console test chat has its own, per-seller limit (TestChatService). */
        limited: Boolean = true,
    ): List<AssistantMessage> {
        val shop = shops.load(context.business)
        // P9.5f: the plan decides the shop's turns per hour, and whether the assistant may answer at all.
        val gate = if (limited) billing?.gate(context.business.id) else null
        if (limited && overLimit(context, gate?.turnsPerHour ?: props.shopTurnsPerHour)) {
            log.info("Rate limit: message {} from customer {} not sent to the LLM", message.waMessageId, context.customer.id)
            if (!customers.botPaused(context.business.id, context.customer.id) && limiter.once("busy:${context.customer.id}", Duration.ofMinutes(1))) {
                val turn = Turn(context.business, context.customer, message.capped(), context.messageLogId, shop,
                    states.load(context.business.id, context.customer.id, props.draftMaxAge))
                val outbox = WhatsAppOutbox(sender, messages, turn)
                outbox.add(ReplyComposer(shop).busy())
                val sent = outbox.replies
                outbox.flush()
                return sent
            }
            return emptyList()
        }
        // P9.5a: over the plan's allowance, or the trial or period has ended: no listening, photo or LLM call.
        gate?.stopReason?.let { reason -> return planStopped(message, context, shop, sender, reason) }
        // Listened to first, so a seller who took the chat over can read what the customer said.
        val (heardRaw, voiceResult) = listen(message, context, shop, heard)
        val heardMessage = heardRaw.capped()
        // Phase I.4: the seller took over this chat, so the bot stays quiet (the message is still logged and shown).
        if (customers.botPaused(context.business.id, context.customer.id)) {
            log.info("Bot paused for customer {}: message {} left for the seller", context.customer.id, message.waMessageId)
            return emptyList()
        }
        // Looked at only when the bot answers: a paused chat's photo is for the seller.
        val photo = look(heardMessage, context, shop, seen)
        val state = states.load(context.business.id, context.customer.id, props.draftMaxAge)
        val turn = Turn(
            context.business, context.customer, heardMessage, context.messageLogId, shop, state,
            referredProductCode = photo?.code ?: referredProduct(message, shop) ?: com.orderassistant.shop.TapToOrder.codeIn(heardMessage.text, shop.products),
            focusProductCode = messages.lastOutboundProduct(context.business.id, context.customer.id, FOCUS_WINDOW)?.let(shop::product)?.code,
        )
        val outbox = WhatsAppOutbox(sender, messages, turn)
        if (heardMessage.modality == Modality.IMAGE) photoReply(turn, photo)?.let { reply ->
            // Phase C.7: a photo with nothing more to read is answered in code, without the agent.
            outbox.add(reply)
            val sent = outbox.replies
            outbox.flush()
            meter(context, voiceResult, photo)
            return sent
        }
        val trigger = trigger(turn, sender, voiceResult) ?: return emptyList()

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
        meter(context, voiceResult, photo)
        return sent
    }

    /**
     * P9.5a: the plan stopped the assistant ([reason]). The customer is told the seller will reply, and a handoff puts
     * the chat in the seller's "Needs reply" list. Once per open handoff: later messages wait quietly for the seller.
     */
    private fun planStopped(message: NormalizedMessage, context: InboundContext, shop: ShopContext, sender: MessageSender, reason: String): List<AssistantMessage> {
        log.info("Plan stopped the assistant for business {} ({}): message {} left for the seller", context.business.id, reason, message.waMessageId)
        if (customers.botPaused(context.business.id, context.customer.id)) return emptyList()
        val handoffRepo = handoffs ?: return emptyList()
        if (handoffRepo.isOpen(context.business.id, context.customer.id)) return emptyList()
        handoffRepo.open(context.business.id, context.customer.id, context.messageLogId, reason)
        val turn = Turn(context.business, context.customer, message.capped(), context.messageLogId, shop,
            states.load(context.business.id, context.customer.id, props.draftMaxAge))
        val outbox = WhatsAppOutbox(sender, messages, turn)
        outbox.add(ReplyComposer(shop).sellerWillReply())
        val sent = outbox.replies
        outbox.flush()
        return sent
    }

    /**
     * P9.5a: one REPLY usage event for the answered message (plus VOICE / PHOTO when those were used). Real customers
     * only (the repository skips test-chat customers), idempotent per message. A failure here is logged, never thrown:
     * the replies are already sent, and a retried turn would answer the customer twice.
     */
    private fun meter(context: InboundContext, voiceResult: Heard?, photo: com.orderassistant.photos.PhotoMatch?) {
        val b = billing ?: return
        val kinds = buildList {
            add(com.orderassistant.billing.UsageKind.REPLY)
            if (voiceResult != null && voiceResult.problem != VoiceProblem.OFF && voiceResult.problem != VoiceProblem.TOO_LONG) add(com.orderassistant.billing.UsageKind.VOICE)
            if (photo != null) add(com.orderassistant.billing.UsageKind.PHOTO)
        }
        try {
            b.record(context.business.id, context.messageLogId, kinds)
        } catch (e: Exception) {
            log.warn("Usage not recorded for message {}: {}", context.messageLogId, e.message)
        }
    }

    /** SEC.8: true when this customer or shop has started too many turns lately (each call counts one). */
    private fun overLimit(context: InboundContext, shopTurnsPerHour: Int): Boolean {
        val customerOk = limiter.tryAcquire("customer:${context.customer.id}", props.customerTurnsPerMinute, Duration.ofMinutes(1))
        val shopOk = customerOk && limiter.tryAcquire("shop:${context.business.id}", shopTurnsPerHour, Duration.ofHours(1))
        return !shopOk
    }

    /** SEC.8: only the first [AgentProperties.maxCustomerText] characters of a message reach any prompt. */
    private fun NormalizedMessage.capped(): NormalizedMessage =
        if ((text?.length ?: 0) <= props.maxCustomerText) this else copy(text = text!!.take(props.maxCustomerText))

    /** What starts the turn. Null means nothing to answer (a reaction or an unsupported message type). */
    private fun trigger(turn: Turn, sender: MessageSender, heard: Heard?): Any? {
        val message = turn.message
        ButtonPress.parse(message.replyId)?.let { return it }
        val text = message.text?.trim()
        if (text.isNullOrEmpty()) {
            if (message.isVoice()) {
                // P4.1: a voice note with no usable words. Say why rather than ignore the customer.
                val composer = ReplyComposer(turn.shop)
                WhatsAppOutbox(sender, messages, turn).apply {
                    add(when (heard?.problem) {
                        VoiceProblem.OFF -> composer.voiceOff()
                        VoiceProblem.TOO_LONG -> composer.voiceTooLong()
                        else -> composer.voiceUnclear()
                    })
                    flush()
                }
            }
            return null
        }
        // Typing "yes" after a proposal means the same as tapping "Yes, confirm".
        if ((message.modality == Modality.TEXT || message.isVoice()) && turn.state.asked == null && isAffirmative(text)) {
            orders.pendingOrder(turn.business.id, turn.customer.id)?.let { return ButtonPress(ButtonPress.Kind.CONFIRM, it.id) }
        }
        return UserMessage(text)
    }

    /**
     * P4.1: a WhatsApp voice note is downloaded (with the shop's token) and listened to, and the turn then reads its
     * transcript like typed text. The console test chat listens itself and passes [heard] in. A retried turn reuses
     * what was heard the first time. A failed download or an unreachable listener is thrown, so the event is retried
     * like any other failed turn instead of the customer being told their note was unclear.
     */
    private fun listen(message: NormalizedMessage, context: InboundContext, shop: ShopContext, heard: Heard?): Pair<NormalizedMessage, Heard?> {
        if (heard != null || !message.isVoice() || !message.text.isNullOrBlank()) return message to heard
        val notes = voice?.takeIf { it.enabled } ?: return message to Heard(null, 0, VoiceProblem.OFF)
        // P9.5a: only on a plan with voice, with the seller's switch on. Never downloaded otherwise.
        val allowed = billing?.voiceAllowed(context.business.id, shop.rules) ?: true
        if (!allowed) return message to Heard(null, 0, VoiceProblem.OFF)
        val mediaId = message.mediaId ?: return message to Heard(null, 0, VoiceProblem.NO_SPEECH)
        val result = notes.heardBefore(context.messageLogId) ?: run {
            val audio = try {
                client.downloadMedia(mediaId, message.businessPhoneNumberId, notes.maxBytes)
            } catch (e: MediaTooLargeException) {
                return message to Heard(null, 0, VoiceProblem.TOO_LONG)
            } catch (e: Exception) {
                throw VoiceUnavailableException("Could not download voice note ${message.waMessageId}: ${e.message}", e)
            }
            notes.hear(context.business.id, context.messageLogId, mediaId, audio.mimeType ?: message.mimeType, audio.bytes, VoiceNotes.hint(shop), allowed)
        }
        return message.copy(text = result.transcript) to result
    }

    private fun NormalizedMessage.isVoice() = isVoice(modality.name)

    /**
     * Phase C.7: a customer's photo is downloaded and matched to a product (the console test chat matches it itself
     * and passes [seen] in). A retried turn reuses the first match. A failed download or model is thrown, so the event
     * is retried like a failed turn. Null when it isn't a photo or photos aren't looked at.
     */
    private fun look(message: NormalizedMessage, context: InboundContext, shop: ShopContext, seen: com.orderassistant.photos.PhotoMatch?): com.orderassistant.photos.PhotoMatch? {
        if (seen != null || message.modality != Modality.IMAGE) return seen
        val looker = photos?.takeIf { it.enabled } ?: return null
        // P9.5a: the seller's photo switch.
        if (billing?.photosAllowed(shop.rules) == false) return null
        val mediaId = message.mediaId ?: return null
        return looker.matchedBefore(context.messageLogId) ?: run {
            val image = try {
                client.downloadMedia(mediaId, message.businessPhoneNumberId, looker.maxBytes)
            } catch (e: MediaTooLargeException) {
                return com.orderassistant.photos.PhotoMatch.NONE
            } catch (e: Exception) {
                throw com.orderassistant.photos.VisionUnavailableException("Could not download photo ${message.waMessageId}: ${e.message}", e)
            }
            looker.match(shop, context.messageLogId, image.bytes, message.text)
        }
    }

    /**
     * Phase C.7: the reply to a photo, or null to read its caption like any message. A photo we're sure of, with no
     * words, gets the product's facts; a photo we can't place gets the likely products to tap, unless its caption
     * names a product (then the caption is read).
     */
    private fun photoReply(turn: Turn, photo: com.orderassistant.photos.PhotoMatch?): AssistantMessage? {
        val composer = ReplyComposer(turn.shop)
        val caption = turn.message.text?.trim().orEmpty()
        val product = photo?.code?.let(turn.shop::product)
        return when {
            product != null && caption.isEmpty() -> composer.photoMatch(product)
            product != null -> null
            caption.isNotEmpty() && namesProduct(caption, turn.shop) -> null
            else -> composer.whichProduct(photo?.candidates.orEmpty())
        }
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

    internal companion object {
        /** How long "it" can mean the product of our last message. */
        val FOCUS_WINDOW: java.time.Duration = java.time.Duration.ofMinutes(30)

        /** A product name or alias appears in [text] as words. */
        fun namesProduct(text: String, shop: ShopContext): Boolean {
            val t = " " + text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ") + " "
            return shop.products.any { p -> (listOf(p.name) + p.aliases).any { n -> n.isNotBlank() && t.contains(" " + n.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim() + " ") } }
        }

        private val affirmative = Regex(
            "(yes|yes please|yes confirm|yes please confirm|yeah|yep|yh|ok|okay|ok confirm|okay confirm|confirm|confirmed|sure|go ahead|correct|that's right|sharp|aane|ɛyɛ|eye)( please)?",
        )

        /** "Yes, please." / "Okay, confirm!" / "yes 👍": punctuation (common in voice transcripts) is ignored. */
        fun isAffirmative(text: String): Boolean =
            affirmative.matches(text.lowercase().replace(Regex("[,.!?👍]+"), " ").replace(Regex("\\s+"), " ").trim())
    }
}
