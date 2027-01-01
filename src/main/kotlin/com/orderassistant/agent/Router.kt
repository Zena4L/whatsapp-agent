package com.orderassistant.agent

import com.orderassistant.delivery.DeliveryChoice
import com.orderassistant.delivery.DeliveryResolver
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.intent.said
import com.orderassistant.shop.match
import com.orderassistant.shop.BookedSlot
import com.orderassistant.shop.Booking
import com.orderassistant.shop.ItemDetail
import com.orderassistant.shop.ServiceAt
import com.orderassistant.shop.Slots
import com.orderassistant.shop.TimeHints
import com.orderassistant.shop.LineDetail
import com.orderassistant.shop.OrderLine
import com.orderassistant.shop.Pricing
import com.orderassistant.shop.Selling
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.AwayMode
import com.orderassistant.shop.Fulfilment
import com.orderassistant.shop.Haggling
import com.orderassistant.shop.Money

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
    /** One of the shop's hand-off words in the message ("refund"), Phase C.4. */
    val handOffWord: String? = null,
    /** Asked for a lower price ("last price?"), Phase C.8. */
    val haggle: Boolean = false,
)

/**
 * Decides what to do with an understood message. Pure code, no LLM: the actions' @Cost methods
 * read the route, so the utility planner always picks the action this returns (see Decision Log).
 */
object Router {
    /** Below this confidence an order is not acted on; we ask instead. */
    const val MIN_CONFIDENCE = 0.3
    /** Largest quantity of one item in a chat order; more goes to the seller as an unclear message. */
    const val MAX_QTY = 10_000

    fun route(
        intent: CustomerIntent, confidence: Double, shop: ShopContext, facts: RoutingFacts,
        details: List<ItemDetail> = emptyList(), booking0: Booking = Booking(), pickup0: Boolean? = null,
    ): TurnAnalysis {
        val booking = settle(booking0, intent, shop)
        val pickup = settlePickup(pickup0, intent, shop)
        fun result(route: Route, missing: Missing? = null, reason: String? = null) =
            TurnAnalysis(intent, route, missing, confidence, reason, details = details, booking = booking, pickup = pickup)

        if (facts.wantsHuman) return result(Route.HAND_OFF, reason = "Customer asked for the seller")
        facts.handOffWord?.let { return result(Route.HAND_OFF, reason = "Customer wrote \"$it\"") }
        // Outside opening hours (Phase C.4): the away message only, or the seller, as the shop chose.
        if (!shop.isOpen) when (shop.rules.away) {
            AwayMode.AWAY_MESSAGE -> return result(Route.GREET).copy(away = true)
            AwayMode.HAND_OFF -> return result(Route.HAND_OFF, reason = "Message outside opening hours")
            AwayMode.TAKE_ORDERS -> {}
        }
        // "Last price?" (Phase C.8): the seller decides, or a fixed-price reply written in code. The LLM never discounts.
        if (facts.haggle) return when (shop.rules.haggling) {
            Haggling.HAND_OFF -> result(Route.HAND_OFF, reason = "Asked for a lower price")
            Haggling.FIXED -> result(Route.GREET).copy(haggle = true)
        }
        if (facts.offTopic) return result(Route.GREET)
        if (facts.notUnderstood) return result(Route.HAND_OFF, reason = "Message not understood")
        return when (intent.intent) {
            IntentType.ORDER_STATUS -> result(Route.ORDER_STATUS)
            IntentType.ASK_QUESTION -> if (intent.items.isNotEmpty() && orderish(intent)) orderRoute(intent, confidence, shop, details, booking, pickup, ::result)
                else result(Route.ANSWER_QUESTION)
            IntentType.CHANGE_ORDER -> when {
                facts.hasPendingOrder || intent.items.isNotEmpty() -> orderRoute(intent, confidence, shop, details, booking, pickup, ::result)
                facts.hasConfirmedOrder -> result(Route.HAND_OFF, reason = "Change to a confirmed order")
                else -> result(Route.CLARIFY, Missing.Unclear)
            }
            IntentType.PLACE_ORDER -> orderRoute(intent, confidence, shop, details, booking, pickup, ::result)
            IntentType.OTHER -> result(Route.GREET)
        }
    }

    /** A question that already names a full item with a place reads as an order ("can I get 2 of the M red?"). */
    private fun orderish(intent: CustomerIntent) = intent.deliveryLocation != null

    private fun orderRoute(
        intent: CustomerIntent,
        confidence: Double,
        shop: ShopContext,
        details: List<ItemDetail>,
        booking: Booking,
        pickup: Boolean?,
        result: (Route, Missing?, String?) -> TurnAnalysis,
    ): TurnAnalysis {
        if (confidence < MIN_CONFIDENCE) return result(Route.CLARIFY, Missing.Unclear, null)
        val missing = firstMissing(intent, shop, details, booking, pickup)
        if (missing is Missing.Slot && missing.offered.isEmpty()) {
            return result(Route.HAND_OFF, null, if (shop.hours.isEmpty()) "No opening hours set for bookings" else "No free times to book")
        }
        if ((missing == Missing.Location || missing is Missing.NotServed) && shop.deliversNowhere) {
            return result(Route.HAND_OFF, null, "The shop has no delivery set up")
        }
        if (missing == null) {
            // Big orders go to the seller instead of a proposal (Phase C.4); items only, before delivery.
            val limit = shop.rules.handOffAboveMinor
            val subtotal = lines(intent, shop, details).sumOf { it.lineTotalMinor }
            if (limit != null && subtotal >= limit) {
                val currency = shop.business.currency
                return result(Route.HAND_OFF, null, "Order of ${Money.format(subtotal, currency)} (you check orders from ${Money.format(limit, currency)})")
            }
        }
        return if (missing == null) result(Route.PROPOSE_ORDER, null, null) else result(Route.CLARIFY, missing, null)
    }

    /**
     * The first thing that stops this order from being priced, in the order a person would ask about it: the item,
     * its options, whether it can be had (stock for counted products, the daily limit for made-to-order ones), its
     * custom details, then the delivery place.
     */
    fun firstMissing(
        intent: CustomerIntent, shop: ShopContext, details: List<ItemDetail> = emptyList(), booking: Booking = Booking(), pickup: Boolean? = null,
    ): Missing? {
        if (intent.items.isEmpty()) return Missing.Product(0, null)
        // SEC.8: a quantity the model made up (0, negative, absurd) is asked about again, not stored or thrown on.
        if (intent.items.any { it.qty !in 1..MAX_QTY }) return Missing.Unclear
        intent.items.forEachIndexed { i, item ->
            val product = shop.product(item.productId) ?: return Missing.Product(i, item.mention.ifBlank { null })
            val chosen = product.chosen(item.said)
            chosen.indexOfFirst { it == null }.takeIf { it >= 0 }?.let { return Missing.Option(i, product.code, product.optionNames[it]) }
            val values = chosen.filterNotNull()
            val variant = product.variant(values)
            if (variant == null || !product.canSell(variant, item.qty)) {
                return Missing.Stock(i, product.code, values, variant?.available?.coerceAtLeast(0) ?: 0)
            }
            product.leftToday?.let { left ->
                val wanted = intent.items.filter { shop.product(it.productId)?.id == product.id }.sumOf { it.qty }
                if (wanted > left) return Missing.FullToday(i, product.code, left)
            }
        }
        intent.items.forEachIndexed { i, item ->
            val product = shop.product(item.productId)!!
            product.selling.details.firstOrNull { name -> detailFor(details, product.code, name) == null }
                ?.let { return Missing.Detail(i, product.code, it) }
        }
        // Services (Phase C.3): where, then when.
        val services = intent.items.withIndex().filter { shop.product(it.value.productId)!!.isService }
        if (services.isNotEmpty()) {
            services.firstOrNull { shop.product(it.value.productId)!!.selling.serviceAt == ServiceAt.BOTH && booking.atHome == null }
                ?.let { return Missing.ServicePlace(it.index, it.value.productId!!) }
            val minutes = minutes(intent, shop)
            val start = booking.startTime()
            if (start == null || !Slots.isFree(shop, start, minutes)) {
                val hint = TimeHints.parse(intent.deliveryTime, Slots.today(shop))
                val offered = Slots.offer(Slots.free(shop, minutes), hint)
                val fullDay = hint?.date?.takeIf { d -> offered.none { it.toLocalDate() == d } }
                val first = services.first()
                return Missing.Slot(first.index, first.value.productId!!, offered, taken = start != null, fullDay = fullDay)
            }
        }
        // The shop's minimum order (Phase C.4), on the items before delivery.
        if (shop.rules.minimumOrderMinor > 0) {
            val subtotal = lines(intent, shop, details).sumOf { it.lineTotalMinor }
            if (subtotal < shop.rules.minimumOrderMinor) return Missing.BelowMinimum(shop.rules.minimumOrderMinor, subtotal, intent.items.size)
        }
        // An address only when something is delivered or a service is done at the customer's home.
        val homeVisit = booking.atHome == true && services.isNotEmpty()
        val goods = services.size < intent.items.size
        if (!goods && !homeVisit) return null
        // Goods can be collected when the shop allows it (Phase C.4); a home visit still needs the address.
        if (!homeVisit) when (shop.rules.fulfilment) {
            Fulfilment.PICKUP -> return null
            Fulfilment.BOTH -> when (pickup) { null -> return Missing.Fulfilment; true -> return null; false -> {} }
            Fulfilment.DELIVERY -> {}
        }
        return when (val delivery = shop.delivery(intent.deliveryLocation)) {
            null -> Missing.Location
            is DeliveryChoice.NotServed -> Missing.NotServed(delivery.place?.label ?: delivery.address, homeVisit)
            // Home visits only go to the shop's own areas, never "by bus".
            is DeliveryChoice.Priced -> if (homeVisit && delivery.quote.byBus) Missing.NotServed(delivery.quote.region ?: delivery.quote.address, true) else null
        }
    }

    /** Minutes the order's services take, one after another. */
    fun minutes(intent: CustomerIntent, shop: ShopContext): Int =
        intent.items.mapNotNull { item -> shop.product(item.productId)?.takeIf { it.isService }?.let { it.minutes * item.qty } }.sum()

    /** True when the order needs a delivery address (goods not collected, or a service at the customer's home). */
    fun needsAddress(intent: CustomerIntent, shop: ShopContext, booking: Booking, pickup: Boolean? = null): Boolean {
        val homeVisit = booking.atHome == true && intent.items.any { shop.product(it.productId)?.isService == true }
        return homeVisit || (intent.items.any { shop.product(it.productId)?.isService == false } && !picksUp(intent, shop, booking, pickup))
    }

    /** True when the order's goods are collected from the shop (Phase C.4). */
    fun picksUp(intent: CustomerIntent, shop: ShopContext, booking: Booking, pickup: Boolean?): Boolean {
        val goods = intent.items.any { shop.product(it.productId)?.isService == false }
        val homeVisit = booking.atHome == true && intent.items.any { shop.product(it.productId)?.isService == true }
        return goods && !homeVisit && when (shop.rules.fulfilment) {
            Fulfilment.PICKUP -> true
            Fulfilment.BOTH -> pickup == true
            Fulfilment.DELIVERY -> false
        }
    }

    private val pickupWords = Regex("""\b(pick\s*(it\s*)?up|pickup|collect|i'?ll come for it|come and take)\b""", RegexOption.IGNORE_CASE)

    /** "I'll pick it up" as a place, read in code. */
    fun saysPickup(text: String?): Boolean = text != null && pickupWords.containsMatchIn(text)

    /**
     * Delivery or pickup, from what we know: fixed when the shop offers only one; for a shop with both, "I'll pick it
     * up" as the place means pickup and any other place means delivery.
     */
    fun settlePickup(pickup: Boolean?, intent: CustomerIntent, shop: ShopContext): Boolean? = when (shop.rules.fulfilment) {
        Fulfilment.DELIVERY -> null
        Fulfilment.PICKUP -> true
        Fulfilment.BOTH -> when {
            saysPickup(intent.deliveryLocation) -> true
            pickup != null -> pickup
            intent.deliveryLocation != null -> false
            else -> null
        }
    }

    /** The booked time and place for a complete order with services (call when [firstMissing] is null); null without services. */
    fun booked(intent: CustomerIntent, shop: ShopContext, booking: Booking): BookedSlot? {
        val start = booking.startTime() ?: return null
        val minutes = minutes(intent, shop).takeIf { it > 0 } ?: return null
        return BookedSlot(Slots.instant(start), Slots.instant(start.plusMinutes(minutes.toLong())), booking.atHome == true)
    }

    /**
     * Fills in what the order already tells us about the booking: the place when every service can only be done one
     * way, and the time when the customer named an exact day and time that is free ("Saturday 10am"), replacing an
     * earlier choice. Pure: "now" is the shop context's.
     */
    fun settle(booking: Booking, intent: CustomerIntent, shop: ShopContext): Booking {
        val services = intent.items.mapNotNull { shop.product(it.productId)?.takeIf { p -> p.isService } }
        if (services.isEmpty()) return booking
        var b = booking
        if (b.atHome == null) {
            val ways = services.map { it.selling.serviceAt }.toSet()
            if (ways == setOf(ServiceAt.SHOP)) b = b.copy(atHome = false)
            if (ways == setOf(ServiceAt.HOME)) b = b.copy(atHome = true)
        }
        val hint = TimeHints.parse(intent.deliveryTime, Slots.today(shop))
        if (hint?.date != null && hint.time != null) {
            val wanted = hint.date.atTime(hint.time)
            if (Slots.isFree(shop, wanted, minutes(intent, shop))) b = b.copy(start = wanted.toString())
        }
        return b
    }

    /** Priced lines for a complete order (call only when [firstMissing] is null). Prices come from the shop. */
    fun lines(intent: CustomerIntent, shop: ShopContext, details: List<ItemDetail> = emptyList()): List<OrderLine> = Pricing.lines(
        intent.items.map { item ->
            val product = shop.product(item.productId)!!
            val given = product.selling.details.mapNotNull { name -> detailFor(details, product.code, name)?.let { LineDetail(name, it) } }
            OrderLine(product, product.variant(product.chosen(item.said))!!, item.qty, details = given)
        },
    )

    private fun detailFor(details: List<ItemDetail>, code: String, name: String): String? =
        details.firstOrNull { it.productCode.equals(code, ignoreCase = true) && it.name.equals(name, ignoreCase = true) }?.value
}

/** Keeps a partly-filled order across clarifying questions. Deterministic: no LLM. */
object Drafts {

    /**
     * Applies a tapped list row to the draft. An option pick replaces whatever the item had for that option (so
     * "black" then a tap on "White" leaves White), keeping the other choices.
     */
    fun applyPick(draft: CustomerIntent?, pick: ListPick, shop: ShopContext? = null): CustomerIntent {
        val base = draft ?: CustomerIntent(IntentType.PLACE_ORDER)
        return when (pick.field) {
            Field.LOCATION -> base.copy(deliveryLocation = pick.value)
            Field.PRODUCT -> base.copy(items = base.items.setOrAdd(pick.itemIndex) { (it ?: RequestedItem(mention = pick.value)).copy(productId = pick.value) })
            Field.OPTION -> base.copy(items = base.items.setOrAdd(pick.itemIndex) { choose(it ?: RequestedItem(), pick, shop) })
            Field.DETAIL, Field.SLOT, Field.PLACE, Field.FULFIL -> base
        }.copy(intent = if (base.intent == IntentType.CHANGE_ORDER) IntentType.CHANGE_ORDER else IntentType.PLACE_ORDER)
    }

    private fun choose(item: RequestedItem, pick: ListPick, shop: ShopContext?): RequestedItem {
        val option = shop?.product(item.productId)?.options?.firstOrNull { it.name.equals(pick.option, ignoreCase = true) }
        val belongs = { v: String -> option?.match(v) != null }
        return item.copy(
            options = item.options.filterNot(belongs) + pick.value,
            size = item.size?.takeUnless(belongs),
        )
    }

    /**
     * Tries to read a short typed answer ("M", "red", "Madina", "forty two") as the answer to the question we asked.
     * Returns null when the text is not exactly one of the options, so the LLM reads it instead.
     */
    private val QUESTION_START = Regex("^(how|what|whats|what's|is|are|do|does|did|can|could|will|would|when|where|which|why|who|abeg|please,? (how|what|can))\\b", RegexOption.IGNORE_CASE)

    private fun namesProduct(text: String, shop: ShopContext): Boolean {
        val words = " " + com.orderassistant.delivery.GhanaPlaces.norm(text) + " "
        return shop.products.any { p -> (listOf(p.name) + p.aliases).any { n -> com.orderassistant.delivery.GhanaPlaces.norm(n).let { it.isNotEmpty() && words.contains(" $it ") } } }
    }

    fun answerAsked(draft: CustomerIntent, asked: Asked, text: String, shop: ShopContext): CustomerIntent? {
        val said = text.trim().trimEnd('.', '!', '?').trim()
        // Addresses are longer than a size or colour ("House 12, near the post office, Asafo, Kumasi").
        val maxLength = if (asked.field == Field.LOCATION) DeliveryResolver.MAX_ADDRESS else 40
        if (said.isEmpty() || said.length > maxLength) return null
        // "How much is the kente tote bag?" while we wait for an address is a question, even if a word in it is a town.
        if (asked.field == Field.LOCATION && (QUESTION_START.containsMatchIn(said) || namesProduct(said, shop))) return null
        val item = draft.items.getOrNull(asked.itemIndex)
        val product = item?.let { shop.product(it.productId) }
        val value = when (asked.field) {
            // An address naming a place we recognise, kept as written; the fee comes later from the shop's rules.
            Field.LOCATION -> DeliveryResolver.recognised(said, shop)
            Field.OPTION -> product?.options?.firstOrNull { it.name.equals(asked.option, ignoreCase = true) }?.match(said)
            // Details are taken word for word before this (see [withDetail]); bookings by [answerBooking].
            Field.DETAIL, Field.SLOT, Field.PLACE, Field.FULFIL -> null
            Field.PRODUCT -> shop.products.singleOrNull { p ->
                p.code.equals(said, ignoreCase = true) || p.name.equals(said, ignoreCase = true) || p.aliases.any { it.equals(said, ignoreCase = true) }
            }?.code
        } ?: return null
        return applyPick(draft, ListPick(asked.field, asked.itemIndex, value, asked.option), shop)
    }

    /**
     * Combines what the LLM read from a new message with the draft. The extractor was given the draft as context,
     * so an order with items is taken as the full, updated order; otherwise the draft items stay and only the
     * delivery details are updated.
     */
    fun merge(draft: CustomerIntent?, extracted: CustomerIntent, shop: ShopContext? = null): CustomerIntent {
        if (draft == null) return extracted
        val hasItems = extracted.items.any { it.productId != null }
        val addsDetail = hasItems || extracted.deliveryLocation != null || extracted.deliveryTime != null ||
            extracted.items.any { it.options.isNotEmpty() || it.size != null }
        val orderIntent = extracted.intent in setOf(IntentType.PLACE_ORDER, IntentType.CHANGE_ORDER) ||
            (extracted.intent == IntentType.OTHER && addsDetail)
        // A question, status check or greeting mid-order: handle it and keep the draft for later.
        if (!orderIntent) return extracted
        return extracted.copy(
            intent = if (draft.intent == IntentType.CHANGE_ORDER) IntentType.CHANGE_ORDER else IntentType.PLACE_ORDER,
            items = if (hasItems) keepUnchangedDetails(draft.items, extracted.items, shop) else fillFromLoose(draft.items, extracted.items, shop),
            deliveryLocation = extracted.deliveryLocation ?: draft.deliveryLocation,
            deliveryTime = extracted.deliveryTime ?: draft.deliveryTime,
        )
    }

    /**
     * The model often leaves out details the customer didn't repeat ("2 of the blue one, size L" after we asked the
     * size). For an item of the same product as a draft item, choices it doesn't replace are kept from the draft.
     */
    private fun keepUnchangedDetails(draftItems: List<RequestedItem>, items: List<RequestedItem>, shop: ShopContext?): List<RequestedItem> =
        items.map { item ->
            val before = draftItems.firstOrNull { it.productId != null && it.productId == item.productId } ?: return@map item
            item.copy(options = item.options + keptChoices(before.options, item, shop), size = item.size ?: before.size)
        }

    /**
     * The draft's choices the new item doesn't answer. With the shop known this is per option ("size L" keeps
     * "black"); without it, the draft's choices are kept only when the new item has none.
     */
    private fun keptChoices(old: List<String>, item: RequestedItem, shop: ShopContext?): List<String> {
        val product = shop?.product(item.productId) ?: return if (item.options.isEmpty()) old else emptyList()
        val answered = product.options.filter { o -> item.said.any { o.match(it) != null } }
        return old.filter { v -> answered.none { it.match(v) != null } && item.options.none { it.equals(v, ignoreCase = true) } }
    }

    /**
     * "in red" / "size M" with no product named: each loose choice goes to the first draft item it fits that has no
     * value for that option yet (by the shop's options when known, else the first item without such a choice).
     */
    private fun fillFromLoose(draftItems: List<RequestedItem>, loose: List<RequestedItem>, shop: ShopContext?): List<RequestedItem> {
        val detail = loose.firstOrNull() ?: return draftItems
        val items = draftItems.toMutableList()
        fun open(item: RequestedItem, value: String): Boolean {
            val product = shop?.product(item.productId) ?: return true
            val chosen = product.chosen(item.said)
            return product.options.withIndex().any { (i, o) -> chosen[i] == null && o.match(value) != null }
        }
        for (value in detail.options) {
            val i = items.indexOfFirst { open(it, value) && (shop != null || it.options.isEmpty()) }
            if (i >= 0) items[i] = items[i].copy(options = items[i].options + value)
        }
        detail.size?.let { size ->
            val i = items.indexOfFirst { it.size == null && open(it, size) }
            if (i >= 0) items[i] = items[i].copy(size = size)
        }
        return items
    }

    /**
     * The customer's answer to a custom-detail question, kept word for word (trimmed, at most
     * [Selling.MAX_DETAIL_ANSWER] characters), replacing any earlier answer for the same product and detail.
     */
    fun withDetail(details: List<ItemDetail>, productCode: String, name: String, answer: String): List<ItemDetail> {
        val value = answer.trim().take(Selling.MAX_DETAIL_ANSWER)
        return details.filterNot { it.productCode.equals(productCode, ignoreCase = true) && it.name.equals(name, ignoreCase = true) } +
            ItemDetail(productCode, name, value)
    }

    /**
     * A tapped or typed answer about the booking: "At my home" / "shop" for PLACE; for SLOT a row's start, or a typed
     * day and time ("Saturday 2pm", "tomorrow"): an exact free time is chosen, a day alone becomes the draft's time so
     * the next list shows that day. Null when the text says nothing about it (then the LLM reads it).
     */
    /** "Delivery or pickup?" answered: a tapped row (DELIVERY / PICKUP) or words; null when the text is neither. */
    fun pickupAnswer(value: String): Boolean? {
        val text = value.trim()
        val words = Regex("[a-z]+").findAll(text.lowercase()).map { it.value }.toSet()
        return when {
            text == "PICKUP" || Router.saysPickup(text) || words.any { it in setOf("pickup", "collect", "myself") } -> true
            text == "DELIVERY" || words.any { it in setOf("deliver", "delivery", "bring", "send", "dispatch", "rider") } -> false
            else -> null
        }
    }

    fun answerBooking(draft: CustomerIntent, booking: Booking, field: Field, value: String, shop: ShopContext): Pair<CustomerIntent, Booking>? {
        val text = value.trim()
        return when (field) {
            Field.PLACE -> {
                val words = Regex("[a-z]+").findAll(text.lowercase()).map { it.value }.toSet()
                when {
                    text == "HOME" || words.any { it in setOf("home", "house", "come", "visit") } -> draft to booking.copy(atHome = true)
                    text == "SHOP" || words.any { it in setOf("shop", "salon", "store", "there", "yours") } -> draft to booking.copy(atHome = false)
                    else -> null
                }
            }
            Field.SLOT -> {
                runCatching { java.time.LocalDateTime.parse(text) }.getOrNull()?.let { return draft to booking.copy(start = it.toString()) }
                val hint = TimeHints.parse(text, Slots.today(shop)) ?: return null
                val minutes = Router.minutes(draft, shop)
                val exact = hint.time?.let { t ->
                    val days = hint.date?.let { listOf(it) } ?: (0L until Slots.HORIZON_DAYS).map { Slots.today(shop).plusDays(it) }
                    days.map { it.atTime(t) }.firstOrNull { Slots.isFree(shop, it, minutes) }
                }
                if (exact != null) draft to booking.copy(start = exact.toString()) else draft.copy(deliveryTime = text) to booking
            }
            else -> null
        }
    }

    private fun <T> List<T>.setOrAdd(index: Int, f: (T?) -> T): List<T> =
        if (index in indices) mapIndexed { i, v -> if (i == index) f(v) else v } else this + f(null)
}
