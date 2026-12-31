package com.orderassistant.agent

import com.embabel.agent.api.common.Ai
import com.embabel.chat.Conversation
import com.embabel.common.ai.model.LlmOptions
import com.orderassistant.delivery.DeliveryChoice
import com.orderassistant.delivery.DeliveryResolver
import com.orderassistant.intent.CatalogResolver
import com.orderassistant.intent.ConfidenceScorer
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentExtractor
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.shop.Money
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.Pricing
import org.slf4j.LoggerFactory

/**
 * What the agent does for each route, as plain methods (the Embabel actions in [ShopActions] only call these
 * and send the reply). Kept apart from Embabel so the logic can be unit-tested with a fake [Ai].
 */
class ShopBrain(
    private val props: AgentProperties,
    private val orders: OrderService,
    private val states: ConversationStateRepository,
    private val handoffs: HandoffRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val extractor = IntentExtractor(LlmOptions.withLlmForRole(props.extractorRole))
    private val resolver = CatalogResolver()
    private val scorer = ConfidenceScorer()
    private val delivery = DeliveryResolver()

    /**
     * P3.4 extractIntent: understands one message and routes it. At most two LLM calls (one retry with thinking).
     * A location pin (P D.4) fills in the delivery place without the LLM. The same question is never asked a third
     * time in a row: the seller takes over instead.
     */
    fun understand(turn: Turn, ai: Ai): TurnAnalysis {
        val pin = turn.message.location
        val analysis = if (pin != null) fromPin(turn, pin) else readMessage(turn, ai)
        // Keep the pin only while the order's place is still the one the pin gave.
        val keptPin = (pin ?: turn.state.pin)?.takeIf { analysis.intent.deliveryLocation == delivery.describePin(it) }
        val asked = turn.state.asked
        if (analysis.route == Route.CLARIFY && analysis.missing != null && asked != null && asked.times >= MAX_SAME_QUESTION &&
            ReplyComposer(turn.shop).clarify(analysis.missing).asked?.sameQuestion(asked) == true
        ) {
            log.info("Asked {} {} times for {}; handing off", asked.field, asked.times, turn.message.waMessageId)
            return analysis.copy(route = Route.HAND_OFF, missing = null, handOffReason = "Asked for the ${asked.field.name.lowercase()} twice", pin = keptPin)
        }
        return analysis.copy(pin = keptPin)
    }

    private fun fromPin(turn: Turn, pin: com.orderassistant.delivery.Pin): TurnAnalysis {
        val draft = (turn.state.draft ?: CustomerIntent(IntentType.PLACE_ORDER)).copy(deliveryLocation = delivery.describePin(pin))
        val intent = if (draft.intent in setOf(IntentType.PLACE_ORDER, IntentType.CHANGE_ORDER)) draft else draft.copy(intent = IntentType.PLACE_ORDER)
        return Router.route(intent, 1.0, turn.shop, routingFacts(turn, ""))
    }

    private fun readMessage(turn: Turn, ai: Ai): TurnAnalysis {
        val shop = turn.shop
        val text = turn.message.text.orEmpty()
        val state = turn.state
        val facts = routingFacts(turn, text)

        // Tapped a row of one of our lists: no LLM needed.
        ListPick.parse(turn.message.replyId)?.let { pick ->
            val draft = Drafts.applyPick(state.draft, pick)
            return Router.route(draft, 1.0, shop, facts.copy(offTopic = false, wantsHuman = false))
        }
        if (facts.wantsHuman || facts.offTopic) return Router.route(state.draft ?: CustomerIntent(IntentType.OTHER), 1.0, shop, facts)

        // A short typed answer to the question we just asked ("M", "Madina"): no LLM needed either.
        if (state.draft != null && state.asked != null) {
            Drafts.answerAsked(state.draft, state.asked, text, shop)?.let { return Router.route(it, 1.0, shop, facts) }
        }

        val catalog = shop.catalog()
        val context = conversationContext(turn)
        fun read(thinking: Int?): Pair<CustomerIntent, Double>? = runCatching {
            val raw = extractor.extract(text, catalog, ai, context, thinking)
            // Resolve, merge with the draft, resolve again: details merged into draft items need catalog spelling too.
            val merged = Drafts.merge(state.draft, resolver.resolve(raw, catalog))
            val intent = resolver.resolve(withReferredProduct(merged, turn.referredProductCode), catalog)
            intent to scorer.score(intent, catalog)
        }.onFailure { log.warn("Extraction failed for {}: {}", turn.message.waMessageId, it.toString()) }.getOrNull()

        var result = read(null)
        if (props.thinkOnRetry && (result == null || result.second < Router.MIN_CONFIDENCE)) {
            log.info("Retrying {} with thinking (confidence {})", turn.message.waMessageId, result?.second)
            result = read(props.thinkingBudget) ?: result
        }
        if (result == null) {
            // Asked once already and still can't read it: let the seller take over rather than loop.
            return if (state.asked == null && state.draft == null) TurnAnalysis(CustomerIntent(IntentType.OTHER), Route.CLARIFY, Missing.Unclear, 0.0)
                else Router.route(CustomerIntent(IntentType.OTHER), 0.0, shop, facts.copy(notUnderstood = true))
        }
        return Router.route(result.first, result.second, shop, facts)
    }

    /** P3.4 proposeOrder: prices from the database (via [Pricing]), nothing reserved yet. */
    fun propose(turn: Turn, analysis: TurnAnalysis): AssistantMessageBase {
        val shop = turn.shop
        val delivery = shop.delivery(analysis.intent.deliveryLocation, analysis.pin) as DeliveryChoice.Priced
        val quote = Pricing.quote(Router.lines(analysis.intent, shop), delivery.quote)
        val order = orders.propose(turn.business.id, turn.customer.id, turn.messageLogId, quote, analysis.intent.deliveryTime)
        // Keep the order as the draft, so "change the size to L" after the proposal edits this order.
        states.save(turn.business.id, turn.customer.id, ConversationState(analysis.intent.copy(intent = IntentType.CHANGE_ORDER), null, analysis.pin))
        return ReplyComposer(shop).proposal(order)
    }

    /** P3.4 clarify: asks about exactly one missing thing and remembers what was asked. */
    fun clarify(turn: Turn, analysis: TurnAnalysis): AssistantMessageBase {
        val previous = turn.state.asked
        val missing = analysis.missing ?: Missing.Unclear
        val asked = ReplyComposer(turn.shop).clarify(missing, again = missing == Missing.Location && previous?.field == Field.LOCATION)
        val question = asked.asked?.let { if (it.sameQuestion(previous)) it.copy(times = previous!!.times + 1) else it }
        val draft = analysis.intent.takeIf { it.items.isNotEmpty() || it.deliveryLocation != null }
        states.save(turn.business.id, turn.customer.id, ConversationState(draft, question, analysis.pin))
        return asked.reply
    }

    /** P3.4 answerProductQuestion: the LLM writes the answer from database facts; the output guardrail checks it. */
    fun answer(turn: Turn, analysis: TurnAnalysis, conversation: Conversation, ai: Ai): AssistantMessageBase {
        val shop = turn.shop
        val composer = ReplyComposer(shop)
        val product = analysis.intent.items.firstNotNullOfOrNull { shop.product(it.productId) } ?: shop.product(turn.referredProductCode)
        val text = runCatching {
            ai.withLlm(LlmOptions.withLlmForRole(props.answerRole).withTemperature(0.2))
                .generateText(answerPrompt(turn, conversation))
                .trim()
        }.onFailure { log.warn("Answer generation failed for {}: {}", turn.message.waMessageId, it.toString()) }.getOrNull()
        if (text.isNullOrBlank()) return composer.productFacts(product)
        val check = PriceClaimGuardRail(shop).check(text)
        if (!check.isValid) {
            log.warn("Answer for {} blocked by output guardrail: {}", turn.message.waMessageId, check.errors.map { it.message })
            return composer.productFacts(product)
        }
        return TextReply(text, ReplyTopic(productId = product?.id))
    }

    fun status(turn: Turn): AssistantMessageBase =
        ReplyComposer(turn.shop).orderStatus(orders.recentOrders(turn.business.id, turn.customer.id))

    fun handOff(turn: Turn, analysis: TurnAnalysis): AssistantMessageBase {
        handoffs.open(turn.business.id, turn.customer.id, turn.messageLogId, analysis.handOffReason ?: "Hand-off")
        return ReplyComposer(turn.shop).handOff()
    }

    fun greet(turn: Turn, analysis: TurnAnalysis): AssistantMessageBase {
        val composer = ReplyComposer(turn.shop)
        return if (OffTopicGuardRail.isOffTopic(turn.message.text.orEmpty())) composer.offTopic() else composer.greet()
    }

    /** P3.4 confirmOrder: reserves stock and confirms, or explains why it can't. */
    fun confirm(turn: Turn, press: ButtonPress): AssistantMessageBase {
        val result = orders.confirm(turn.business.id, turn.customer.id, press.orderId)
        if (result is com.orderassistant.shop.ConfirmResult.Confirmed) states.clear(turn.business.id, turn.customer.id)
        return ReplyComposer(turn.shop).confirmResult(result)
    }

    /** P3.4 changeOrder: the next message edits the pending order (kept as the draft by [propose]). */
    fun change(turn: Turn, press: ButtonPress): AssistantMessageBase {
        val order = orders.view(turn.business.id, press.orderId)
        return ReplyComposer(turn.shop).askWhatToChange(order)
    }

    private fun routingFacts(turn: Turn, text: String): RoutingFacts {
        val recent = orders.recentOrders(turn.business.id, turn.customer.id, 5)
        return RoutingFacts(
            hasPendingOrder = recent.any { it.status == com.orderassistant.domain.OrderStatus.PENDING_CONFIRMATION },
            hasConfirmedOrder = recent.any { it.status != com.orderassistant.domain.OrderStatus.PENDING_CONFIRMATION },
            wantsHuman = HumanRequest.isRequest(text),
            offTopic = OffTopicGuardRail.isOffTopic(text),
        )
    }

    /** What the extractor needs to know about the conversation: the draft order and the question we asked. */
    private fun conversationContext(turn: Turn): String? {
        val lines = mutableListOf<String>()
        turn.state.draft?.let { d ->
            if (d.items.isNotEmpty()) lines += "Order so far: " + d.items.joinToString("; ") { i ->
                listOfNotNull("${i.qty} x ${i.productId ?: i.mention}", i.variant, i.size?.let { "size $it" }).joinToString(", ")
            }
            d.deliveryLocation?.let { lines += "Delivery: $it" }
        }
        turn.state.asked?.let { lines += "We asked the customer for: ${it.field.name.lowercase()}" }
        turn.referredProductCode?.let { lines += "The customer is replying about product $it (\"this one\" means $it)." }
        return lines.joinToString("\n").ifBlank { null }
    }

    /** P3.5: "this one" — an item without a product, in a reply to a product, is that product. */
    private fun withReferredProduct(intent: CustomerIntent, code: String?): CustomerIntent {
        if (code == null) return intent
        if (intent.items.isEmpty() && intent.intent == IntentType.PLACE_ORDER) {
            return intent.copy(items = listOf(RequestedItem(productId = code, mention = "this one")))
        }
        return intent.copy(items = intent.items.map { if (it.productId == null) it.copy(productId = code) else it })
    }

    private fun answerPrompt(turn: Turn, conversation: Conversation): String {
        val shop = turn.shop
        val currency = shop.business.currency
        val products = shop.products.joinToString("\n") { p ->
            val opts = listOfNotNull(
                p.colours.takeIf { it.isNotEmpty() }?.let { "colours ${it.joinToString("/")}" },
                p.sizes.takeIf { it.isNotEmpty() }?.let { "sizes ${it.joinToString("/")}" },
            ).joinToString(", ")
            "- ${p.name}: ${Money.format(p.priceMinor, currency)}; ${opts.ifEmpty { "one option" }}; ${if (p.available() > 0) "in stock" else "sold out"}" +
                (p.description?.let { "; $it" } ?: "")
        }
        val zones = deliveryFacts(shop)
        val history = conversation.messages.takeLast(props.historyMessages).joinToString("\n") { "${it.role.name.lowercase()}: ${it.content}" }
        val customerOrders = orders.recentOrders(turn.business.id, turn.customer.id).joinToString("\n") { o ->
            "- ${o.createdAt.toString().take(10)}: ${o.lines.joinToString(", ") { "${it.qty} ${it.productName}" }}, " +
                "delivery to ${o.deliveryLocation ?: "-"}${o.deliveryTimeText?.let { " ($it)" } ?: ""}, status ${o.status.name.lowercase().replace('_', ' ')}"
        }.ifEmpty { "none" }
        return """
            You are the WhatsApp assistant of ${shop.business.name}, a small shop in ${shop.business.country}. Answer the customer's
            latest message in one to three short, friendly sentences, in simple English.

            Only use these facts. If the answer is not here, say you will ask ${shop.business.name} and get back to them.
            Never invent prices, discounts, totals, stock numbers or delivery fees, never add amounts together, and
            never say an order is paid or confirmed. Talk only about this shop.

            About the shop: ${shop.description ?: "-"}
            Policies: ${shop.policies ?: "-"}
            Products:
            ${products.replace("\n", "\n            ")}
            Delivery: $zones
            This customer's orders (from our records; don't give totals or say anything is paid):
            ${customerOrders.replace("\n", "\n            ")}

            Recent conversation:
            ${history.replace("\n", "\n            ")}

            Customer's latest message: ${turn.message.text.orEmpty()}
        """.trimIndent()
    }

    /** Delivery rules in words for the answer prompt (fees from the database). */
    private fun deliveryFacts(shop: com.orderassistant.shop.ShopContext): String {
        val currency = shop.business.currency
        val areas = shop.areas.joinToString(", ") { "${it.name} ${Money.format(it.feeMinor, currency)}" }
        return if (shop.nationwide) {
            val station = shop.delivery.stationFeeMinor
            (if (areas.isNotEmpty()) "our own rider delivers to $areas; " else "") +
                "anywhere else in Ghana we send it by bus: " +
                (if (station > 0) "${Money.format(station, currency)} to take it to the bus station, " else "free to the bus station, ") +
                "and the customer pays the bus or driver when it arrives (we don't know that fare)"
        } else {
            "only to these areas: ${areas.ifEmpty { "none yet" }}"
        }
    }

    private companion object {
        /** After asking the same question this many times in a row, hand off instead of asking again. */
        const val MAX_SAME_QUESTION = 2
    }
}
