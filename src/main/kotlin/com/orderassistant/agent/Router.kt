package com.orderassistant.agent

import com.orderassistant.delivery.DeliveryChoice
import com.orderassistant.delivery.DeliveryResolver
import com.orderassistant.intent.CatalogResolver
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.shop.OrderLine
import com.orderassistant.shop.ShopContext

/** Facts about the conversation that routing needs besides the message itself. */
data class RoutingFacts(
    val hasPendingOrder: Boolean = false,
    val hasConfirmedOrder: Boolean = false,
    /** The customer asked for a person ("call me", "I want to talk to the seller"). */
    val wantsHuman: Boolean = false,
    /** The message is not about the shop (P3.6 input guardrail). */
    val offTopic: Boolean = false,
    /** The extractor failed or returned nothing usable twice. */
    val notUnderstood: Boolean = false,
)

/**
 * Decides what to do with an understood message. Pure code, no LLM: the actions' @Cost methods
 * read the route, so the utility planner always picks the action this returns (see Decision Log).
 */
object Router {
    /** Below this confidence an order is not acted on; we ask instead. */
    const val MIN_CONFIDENCE = 0.3

    fun route(intent: CustomerIntent, confidence: Double, shop: ShopContext, facts: RoutingFacts): TurnAnalysis {
        fun result(route: Route, missing: Missing? = null, reason: String? = null) =
            TurnAnalysis(intent, route, missing, confidence, reason)

        if (facts.wantsHuman) return result(Route.HAND_OFF, reason = "Customer asked for the seller")
        if (facts.offTopic) return result(Route.GREET)
        if (facts.notUnderstood) return result(Route.HAND_OFF, reason = "Message not understood")
        return when (intent.intent) {
            IntentType.ORDER_STATUS -> result(Route.ORDER_STATUS)
            IntentType.ASK_QUESTION -> if (intent.items.isNotEmpty() && orderish(intent)) orderRoute(intent, confidence, shop, ::result)
                else result(Route.ANSWER_QUESTION)
            IntentType.CHANGE_ORDER -> when {
                facts.hasPendingOrder || intent.items.isNotEmpty() -> orderRoute(intent, confidence, shop, ::result)
                facts.hasConfirmedOrder -> result(Route.HAND_OFF, reason = "Change to a confirmed order")
                else -> result(Route.CLARIFY, Missing.Unclear)
            }
            IntentType.PLACE_ORDER -> orderRoute(intent, confidence, shop, ::result)
            IntentType.OTHER -> result(Route.GREET)
        }
    }

    /** A question that already names a full item with a place reads as an order ("can I get 2 of the M red?"). */
    private fun orderish(intent: CustomerIntent) = intent.deliveryLocation != null

    private fun orderRoute(
        intent: CustomerIntent,
        confidence: Double,
        shop: ShopContext,
        result: (Route, Missing?, String?) -> TurnAnalysis,
    ): TurnAnalysis {
        if (confidence < MIN_CONFIDENCE) return result(Route.CLARIFY, Missing.Unclear, null)
        val missing = firstMissing(intent, shop)
        if ((missing == Missing.Location || missing is Missing.NotServed) && shop.deliversNowhere) {
            return result(Route.HAND_OFF, null, "The shop has no delivery set up")
        }
        return if (missing == null) result(Route.PROPOSE_ORDER, null, null) else result(Route.CLARIFY, missing, null)
    }

    /** The first thing that stops this order from being priced, in the order a person would ask about it. */
    fun firstMissing(intent: CustomerIntent, shop: ShopContext): Missing? {
        if (intent.items.isEmpty()) return Missing.Product(0, null)
        intent.items.forEachIndexed { i, item ->
            val product = shop.product(item.productId) ?: return Missing.Product(i, item.mention.ifBlank { null })
            if (product.colours.isNotEmpty() && product.colours.none { it.equals(item.variant, ignoreCase = true) }) {
                return Missing.Colour(i, product.code)
            }
            if (product.sizes.isNotEmpty() && product.sizes.none { it.equals(item.size, ignoreCase = true) }) {
                return Missing.Size(i, product.code)
            }
            val variant = product.variant(item.variant?.takeIf { product.colours.isNotEmpty() }, item.size?.takeIf { product.sizes.isNotEmpty() })
            val available = variant?.available ?: 0
            if (available < item.qty) return Missing.Stock(i, product.code, variant?.colour, variant?.size, available)
        }
        return when (val delivery = shop.delivery(intent.deliveryLocation)) {
            null -> Missing.Location
            is DeliveryChoice.NotServed -> Missing.NotServed(delivery.place?.label ?: delivery.address)
            is DeliveryChoice.Priced -> null
        }
    }

    /** Priced lines for a complete order (call only when [firstMissing] is null). Prices come from the shop. */
    fun lines(intent: CustomerIntent, shop: ShopContext): List<OrderLine> = intent.items.map { item ->
        val product = shop.product(item.productId)!!
        val variant = product.variant(item.variant?.takeIf { product.colours.isNotEmpty() }, item.size?.takeIf { product.sizes.isNotEmpty() })!!
        OrderLine(product, variant, item.qty)
    }
}

/** Keeps a partly-filled order across clarifying questions. Deterministic: no LLM. */
object Drafts {

    /** Applies a tapped list row to the draft. */
    fun applyPick(draft: CustomerIntent?, pick: ListPick): CustomerIntent {
        val base = draft ?: CustomerIntent(IntentType.PLACE_ORDER)
        return when (pick.field) {
            Field.LOCATION -> base.copy(deliveryLocation = pick.value)
            Field.PRODUCT -> base.copy(items = base.items.setOrAdd(pick.itemIndex) { (it ?: RequestedItem(mention = pick.value)).copy(productId = pick.value) })
            Field.COLOUR -> base.copy(items = base.items.setOrAdd(pick.itemIndex) { (it ?: RequestedItem()).copy(variant = pick.value) })
            Field.SIZE -> base.copy(items = base.items.setOrAdd(pick.itemIndex) { (it ?: RequestedItem()).copy(size = pick.value) })
        }.copy(intent = if (base.intent == IntentType.CHANGE_ORDER) IntentType.CHANGE_ORDER else IntentType.PLACE_ORDER)
    }

    /**
     * Tries to read a short typed answer ("M", "red", "Madina", "forty two") as the answer to the question we asked.
     * Returns null when the text is not exactly one of the options, so the LLM reads it instead.
     */
    fun answerAsked(draft: CustomerIntent, asked: Asked, text: String, shop: ShopContext): CustomerIntent? {
        val said = text.trim().trimEnd('.', '!', '?').trim()
        // Addresses are longer than a size or colour ("House 12, near the post office, Asafo, Kumasi").
        val maxLength = if (asked.field == Field.LOCATION) DeliveryResolver.MAX_ADDRESS else 40
        if (said.isEmpty() || said.length > maxLength) return null
        val item = draft.items.getOrNull(asked.itemIndex)
        val product = item?.let { shop.product(it.productId) }
        val value = when (asked.field) {
            // An address naming a place we recognise, kept as written; the fee comes later from the shop's rules.
            Field.LOCATION -> DeliveryResolver.recognised(said, shop)
            Field.COLOUR -> product?.colours?.singleOrNull { it.equals(said, ignoreCase = true) }
            Field.SIZE -> product?.sizes?.singleOrNull { CatalogResolver.sizeKey(it) == CatalogResolver.sizeKey(said) }
            Field.PRODUCT -> shop.products.singleOrNull { p ->
                p.code.equals(said, ignoreCase = true) || p.name.equals(said, ignoreCase = true) || p.aliases.any { it.equals(said, ignoreCase = true) }
            }?.code
        } ?: return null
        return applyPick(draft, ListPick(asked.field, asked.itemIndex, value))
    }

    /**
     * Combines what the LLM read from a new message with the draft. The extractor was given the draft as context,
     * so an order with items is taken as the full, updated order; otherwise the draft items stay and only the
     * delivery details are updated.
     */
    fun merge(draft: CustomerIntent?, extracted: CustomerIntent): CustomerIntent {
        if (draft == null) return extracted
        val hasItems = extracted.items.any { it.productId != null }
        val addsDetail = hasItems || extracted.deliveryLocation != null || extracted.deliveryTime != null ||
            extracted.items.any { it.variant != null || it.size != null }
        val orderIntent = extracted.intent in setOf(IntentType.PLACE_ORDER, IntentType.CHANGE_ORDER) ||
            (extracted.intent == IntentType.OTHER && addsDetail)
        // A question, status check or greeting mid-order: handle it and keep the draft for later.
        if (!orderIntent) return extracted
        return extracted.copy(
            intent = if (draft.intent == IntentType.CHANGE_ORDER) IntentType.CHANGE_ORDER else IntentType.PLACE_ORDER,
            items = if (hasItems) keepUnchangedDetails(draft.items, extracted.items) else fillFromLoose(draft.items, extracted.items),
            deliveryLocation = extracted.deliveryLocation ?: draft.deliveryLocation,
            deliveryTime = extracted.deliveryTime ?: draft.deliveryTime,
        )
    }

    /**
     * The model often leaves out details the customer didn't repeat ("2 of the blue one, size L" after we asked the
     * size). For an item of the same product as a draft item, a missing colour or size is kept from the draft.
     */
    private fun keepUnchangedDetails(draftItems: List<RequestedItem>, items: List<RequestedItem>): List<RequestedItem> =
        items.map { item ->
            val before = draftItems.firstOrNull { it.productId != null && it.productId == item.productId } ?: return@map item
            item.copy(variant = item.variant ?: before.variant, size = item.size ?: before.size)
        }

    /** "in red" / "size M" with no product named: apply to the first draft item still missing that detail. */
    private fun fillFromLoose(draftItems: List<RequestedItem>, loose: List<RequestedItem>): List<RequestedItem> {
        val detail = loose.firstOrNull() ?: return draftItems
        var colourUsed = detail.variant == null
        var sizeUsed = detail.size == null
        return draftItems.map { item ->
            var out = item
            if (!colourUsed && item.variant == null) { out = out.copy(variant = detail.variant); colourUsed = true }
            if (!sizeUsed && item.size == null) { out = out.copy(size = detail.size); sizeUsed = true }
            out
        }
    }

    private fun <T> List<T>.setOrAdd(index: Int, f: (T?) -> T): List<T> =
        if (index in indices) mapIndexed { i, v -> if (i == index) f(v) else v } else this + f(null)
}
