package com.orderassistant.agent

import com.orderassistant.domain.OrderStatus
import com.orderassistant.shop.ConfirmResult
import com.orderassistant.shop.EmojiLevel
import com.orderassistant.shop.MessageKey
import com.orderassistant.shop.Messages
import com.orderassistant.shop.Money
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.OpenHours
import com.orderassistant.shop.SellingMode
import com.orderassistant.shop.Slots
import com.orderassistant.shop.ShopProduct
import com.orderassistant.shop.describeOptions
import com.orderassistant.whatsapp.ListRow
import com.orderassistant.whatsapp.ListSection
import com.orderassistant.whatsapp.ReplyButton

/**
 * Every reply that contains a price, total, stock level or order status is written here, in code, from database
 * values (hard rule: the LLM never states prices, stock or paid status). WhatsApp limits are applied here too:
 * 1-3 buttons with titles up to 20 characters, list rows up to 10 with titles up to 24 characters.
 */
class ReplyComposer(private val shop: ShopContext) {
    private val currency = shop.business.currency
    private fun money(minor: Long) = Money.format(minor, currency)

    /**
     * Phase C.5: the message [key] in the shop's own wording, or the default (without emoji when the seller turned them
     * off), with its placeholders filled from [values] and the shop name. The values are always built here, in code.
     */
    private fun say(key: MessageKey, values: Map<String, String> = emptyMap()): String {
        val text = shop.messages[key] ?: if (shop.voice.emoji == EmojiLevel.NONE) Messages.stripEmoji(key.default) else key.default
        return Messages.fill(text, mapOf("shop" to shop.business.name) + values)
    }

    /** The seller's sign-off, added to confirmations. */
    private fun signOff(): String = shop.voice.signOff?.trim()?.takeIf { it.isNotEmpty() }?.let { " $it" } ?: ""

    fun proposal(order: OrderView): ButtonsReply = ButtonsReply(
        say(MessageKey.PROPOSAL, mapOf("order" to summary(order, "").trim('\n'))),
        listOf(
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CONFIRM, order.id), "Yes, confirm"),
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CHANGE, order.id), "Change something"),
        ),
        ReplyTopic(orderId = order.id),
    )

    /** Phase C.4: an order under the shop's auto-confirm amount, confirmed without asking; every line is still shown. */
    fun autoConfirmed(order: OrderView): TextReply = TextReply(
        summary(order, "Here is your order:") + confirmedText(order),
        ReplyTopic(orderId = order.id),
    )

    /** The order's lines, booking, delivery or pickup and totals, each on its own line (ends with a new line). */
    private fun summary(order: OrderView, heading: String): String = buildString {
            if (heading.isNotEmpty()) appendLine(heading)
            order.lines.forEach { l ->
                val bulk = if (l.unitPriceMinor < l.listPriceMinor) " (${money(l.unitPriceMinor)} each, bulk price)" else ""
                appendLine("• ${line(l)} — ${money(l.unitPriceMinor * l.qty)}$bulk")
                l.details.forEach { appendLine("   ${it.name}: \"${it.value}\"") }
                l.productId?.let(shop::product)?.let(::timing)?.let { appendLine("   $it") }
            }
            order.scheduledAt?.let { start ->
                appendLine("When: ${Slots.range(start, order.scheduledEnd!!)}")
                appendLine(if (order.serviceAtHome == true) "Where: at your home" else "Where: at ${shopPlace()}")
            }
            // A home visit with nothing to deliver reads as an address and a visit fee.
            val visitOnly = order.serviceAtHome == true && order.lines.none { l -> l.productId?.let(shop::product)?.isService == false }
            when {
                order.pickup -> {
                    appendLine("Pickup: ${shopPlace()}")
                    appendLine("Total: ${money(order.totalMinor)}")
                }
                order.deliveryLocation == null -> appendLine("Total: ${money(order.totalMinor)}")
                order.deliveryByBus -> {
                    appendLine("Deliver to: ${order.deliveryLocation}${order.deliveryTimeText?.let { " ($it)" } ?: ""}")
                    if (order.deliveryFeeMinor > 0) appendLine("Sent by bus: ${money(order.deliveryFeeMinor)} to take it to the bus station")
                    else appendLine("Sent by bus: we take it to the bus station for free")
                    appendLine("Total: ${money(order.totalMinor)}")
                    appendLine("You pay the bus or driver when it arrives (not included).")
                }
                else -> {
                    appendLine("${if (visitOnly) "Address" else "Deliver to"}: ${order.deliveryLocation}${order.deliveryTimeText?.let { " ($it)" } ?: ""}")
                    appendLine("${if (visitOnly) "Home visit fee" else "Delivery"}: ${money(order.deliveryFeeMinor)}")
                    appendLine("Total: ${money(order.totalMinor)}")
                }
            }
            if (order.depositMinor > 0) appendLine("Deposit to pay first: ${money(order.depositMinor)}${depositNote(order)?.let { " ($it)" } ?: ""}")
            cutOffNote(order)?.let { appendLine(it) }
        }

    /** Where the shop is: its name, with the pickup address when the seller gave one. */
    private fun shopPlace(): String = shop.business.name + (shop.rules.pickupAddress?.takeIf { it.isNotBlank() }?.let { ", $it" } ?: "")

    /**
     * Phase C.4: after the shop's cut-off time, delivered or collected goods go out the next day. Services and
     * made-to-order or pre-order timing are said elsewhere.
     */
    private fun cutOffNote(order: OrderView): String? {
        val cutOff = shop.rules.cutOffTime() ?: return null
        val goods = order.lines.any { l -> l.productId?.let(shop::product)?.let { it.mode == SellingMode.STOCK || it.mode == SellingMode.ONE_OFF } == true }
        if (!goods || (order.deliveryLocation == null && !order.pickup)) return null
        val now = java.time.LocalDateTime.ofInstant(shop.now, Slots.ZONE)
        val tomorrow = now.toLocalDate().plusDays(1).format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.ENGLISH))
        return when {
            now.toLocalTime().isBefore(cutOff) && order.pickup -> "Orders confirmed before $cutOff are ready for pickup the same day."
            now.toLocalTime().isBefore(cutOff) -> "Orders confirmed before $cutOff go out the same day."
            order.pickup -> "Orders confirmed after $cutOff are ready the next day, so yours will be ready for pickup on $tomorrow."
            else -> "Orders confirmed after $cutOff go out the next day, so yours will go out on $tomorrow."
        }
    }

    /** What the deposit is a share of, when it's one simple percent. */
    private fun depositNote(order: OrderView): String? {
        val shopPercent = shop.rules.payment.depositPercent
        val pre = depositPercent(order)
        val hasPre = order.lines.any { l -> l.productId?.let(shop::product)?.mode == SellingMode.PRE_ORDER }
        val hasOthers = order.lines.any { l -> l.productId?.let(shop::product)?.mode != SellingMode.PRE_ORDER }
        return when {
            // Only the pre-order pays a deposit (no shop deposit, or nothing else in the order).
            pre != null && (shopPercent == 0 || !hasOthers) -> "$pre% of the pre-order"
            !hasPre && shopPercent > 0 -> "$shopPercent% of the items"
            else -> null
        }
    }

    /** The confirmation sentence: total, what to pay first, how to pay, and when a closed shop will handle it. */
    private fun confirmedText(order: OrderView): String {
        val total = money(order.totalMinor) + (if (order.deliveryByBus) " (plus the bus fare, paid on arrival)" else "")
        val pickup = if (order.pickup && order.scheduledAt == null) " Collect it at ${shopPlace()}." else ""
        val pay = shop.rules.payment
        val payText = if (pay.any()) {
            val ways = listOfNotNull(
                pay.momoNumber?.takeIf { pay.hasMomo() }?.let { n -> "${pay.momoNetwork?.takeIf(String::isNotBlank)?.let { "$it " } ?: ""}MoMo to $n" + (pay.momoName?.takeIf(String::isNotBlank)?.let { " ($it)" } ?: "") },
                pay.bank?.takeIf(String::isNotBlank)?.let { "bank transfer: $it" },
                if (pay.payOnDelivery) (if (order.pickup || order.scheduledAt != null) "pay when you come" else "pay on delivery") else null,
            )
            val first = if (order.depositMinor > 0) "Please pay the deposit of ${money(order.depositMinor)} first, by " else "You can pay by "
            " $first${ways.joinToString(", or ")}."
        } else {
            (if (order.depositMinor > 0) " Please pay the deposit of ${money(order.depositMinor)} first:" else "") +
                " ${shop.business.name} will send you payment details shortly."
        }
        val closed = if (!shop.isOpen) OpenHours.nextOpening(shop.hours, shop.now)?.let { " We're closed now; we'll handle your order when we open, ${openingText(it)}." } ?: "" else ""
        val values = mapOf("total" to total, "pickup" to pickup, "payment" to payText, "closed" to closed)
        val text = order.scheduledAt?.let {
            say(MessageKey.BOOKING_CONFIRMED, values + mapOf("when" to Slots.range(it, order.scheduledEnd!!),
                "where" to if (order.serviceAtHome == true) "at your home" else "at ${shopPlace()}"))
        } ?: say(MessageKey.CONFIRMED, values)
        return text + signOff()
    }

    private fun openingText(t: java.time.LocalDateTime): String {
        val today = java.time.LocalDate.ofInstant(shop.now, Slots.ZONE)
        val day = when (t.toLocalDate()) {
            today -> "today"
            today.plusDays(1) -> "tomorrow"
            else -> t.format(java.time.format.DateTimeFormatter.ofPattern("EEEE", java.util.Locale.ENGLISH))
        }
        return "$day at ${t.toLocalTime()}"
    }

    /** Phase C.4: outside opening hours, with the away message on. The seller's own words are sent as written. */
    fun away(): TextReply {
        val own = shop.rules.awayMessage?.trim()?.takeIf { it.isNotEmpty() }
        val next = OpenHours.nextOpening(shop.hours, shop.now)?.let { " We open again ${openingText(it)}." } ?: ""
        return TextReply(own ?: "Thanks for your message! ${shop.business.name} is closed right now.$next We'll reply when we're back.")
    }

    /**
     * Phase C.8: "last price?" in a shop whose prices are fixed. Any quantity prices the product has are offered,
     * from the database; nothing else is promised. The order being put together is kept as it is.
     */
    fun fixedPrice(product: ShopProduct?): TextReply {
        val deals = product?.selling?.priceBreaks.orEmpty().joinToString("") { b ->
            " Buy ${b.minQty} or more and pay ${money(b.priceMinor)} each."
        }.let { if (it.isEmpty()) "" else " For ${product!!.name}:$it" }
        return TextReply(say(MessageKey.HAGGLE_FIXED, mapOf("deals" to deals)), ReplyTopic(productId = product?.id))
    }

    fun confirmResult(result: ConfirmResult): TextReply = when (result) {
        is ConfirmResult.Confirmed -> TextReply(confirmedText(result.order), ReplyTopic(orderId = result.order.id))
        is ConfirmResult.AlreadyConfirmed -> TextReply(
            "This order is already confirmed (total ${money(result.order.totalMinor)}).", ReplyTopic(orderId = result.order.id),
        )
        is ConfirmResult.OutOfStock -> TextReply(
            listOfNotNull(
                result.unavailable.takeIf { it.isNotEmpty() }?.let { ls -> "Sorry, ${ls.joinToString(" and ") { line(it) }} just sold out, so I couldn't confirm." },
                result.fullToday.takeIf { it.isNotEmpty() }?.let { ls -> "Sorry, we can't take any more ${ls.map { it.productName }.distinct().joinToString(" or ")} today, so I couldn't confirm." },
            ).joinToString(" ") + " Would you like a different one?",
            ReplyTopic(orderId = result.order.id),
        )
        is ConfirmResult.SlotTaken -> TextReply(
            "Sorry, that time was just booked by someone else, so I couldn't confirm. Please choose another time.", ReplyTopic(orderId = result.order.id),
        )
        is ConfirmResult.NotPending -> TextReply("That order was replaced by a newer one. Please confirm the latest order I sent.")
        ConfirmResult.NotFound -> TextReply("I couldn't find that order. What would you like to order?")
    }

    fun askWhatToChange(order: OrderView?): TextReply = TextReply(
        say(MessageKey.CHANGE, mapOf("options" to changeable())),
        ReplyTopic(orderId = order?.id),
    )

    /** Asks about exactly one missing thing (P3.4 clarify), with tap-to-choose options where there are any. */
    fun clarify(missing: Missing, again: Boolean = false): AssistantMessageWithAsked = when (missing) {
        Missing.Unclear -> AssistantMessageWithAsked(
            TextReply(say(MessageKey.UNCLEAR, mapOf("options" to unclearOptions()))), null,
        )
        is Missing.Product -> {
            val intro = missing.mention?.let { "We don't have \"$it\". " } ?: ""
            AssistantMessageWithAsked(
                list("${intro}Which item would you like?", "Choose item", shop.products.map { p ->
                    ListRow(ListPick.id(Field.PRODUCT, missing.itemIndex, p.code), p.name, money(p.priceMinor))
                }),
                Asked(Field.PRODUCT, missing.itemIndex),
            )
        }
        is Missing.Option -> {
            val p = shop.product(missing.productCode)!!
            val i = p.optionNames.indexOfFirst { it.equals(missing.option, ignoreCase = true) }
            val inStock = p.options.getOrNull(i)?.values.orEmpty().filter { v -> p.variants.any { it.values.getOrNull(i) == v && p.canSell(it) } }
            AssistantMessageWithAsked(
                list("Which ${missing.option.lowercase()} of the ${p.name}?", "Choose ${missing.option.lowercase()}",
                    inStock.map { ListRow(ListPick.id(Field.OPTION, missing.itemIndex, it, missing.option), it) }, p),
                Asked(Field.OPTION, missing.itemIndex, option = missing.option),
            )
        }
        is Missing.Stock -> {
            val p = shop.product(missing.productCode)!!
            val what = describeOptions(p.optionNames, missing.values)
            val named = "${p.name}${if (what.isNotEmpty()) " ($what)" else ""}"
            val head = when {
                p.mode == SellingMode.ONE_OFF && missing.available > 0 -> "There's only one of the $named."
                p.mode == SellingMode.ONE_OFF -> "Sorry, the $named has just been sold: it was one of a kind."
                missing.available > 0 -> "We only have ${missing.available} of the ${p.name} ($what) left."
                else -> "Sorry, the $named is sold out."
            }
            val (k, values) = alternatives(p, missing.values)
            if (k != null) {
                val option = p.optionNames[k]
                AssistantMessageWithAsked(
                    list("$head Which ${option.lowercase()} instead?", "Choose ${option.lowercase()}",
                        values.map { ListRow(ListPick.id(Field.OPTION, missing.itemIndex, it, option), it) }, p),
                    Asked(Field.OPTION, missing.itemIndex, option = option),
                )
            } else {
                AssistantMessageWithAsked(TextReply("$head Would you like something else?", ReplyTopic(productId = p.id)), Asked(Field.PRODUCT, missing.itemIndex))
            }
        }
        is Missing.FullToday -> {
            val p = shop.product(missing.productCode)!!
            if (missing.left > 0) AssistantMessageWithAsked(
                TextReply("We can only take ${missing.left} more ${p.name} today. How many would you like?", ReplyTopic(productId = p.id)), null,
            ) else AssistantMessageWithAsked(
                TextReply("Sorry, the ${p.name} is fully booked for today. Please message us tomorrow, or would you like something else?", ReplyTopic(productId = p.id)),
                Asked(Field.PRODUCT, missing.itemIndex),
            )
        }
        Missing.Fulfilment -> AssistantMessageWithAsked(
            list(say(MessageKey.ASK_FULFILMENT, mapOf("pickup" to shopPlace())), "Choose one", listOf(
                ListRow(ListPick.id(Field.FULFIL, 0, "DELIVERY"), "Deliver it", if (shop.areas.isNotEmpty()) "Delivery fee depends on the area" else null),
                ListRow(ListPick.id(Field.FULFIL, 0, "PICKUP"), "I'll pick it up", "No delivery fee"),
            )),
            Asked(Field.FULFIL),
        )
        is Missing.BelowMinimum -> AssistantMessageWithAsked(
            TextReply(say(MessageKey.BELOW_MINIMUM, mapOf("minimum" to money(missing.minimumMinor), "subtotal" to money(missing.subtotalMinor)))),
            Asked(Field.PRODUCT, missing.itemCount),
        )
        is Missing.ServicePlace -> {
            val p = shop.product(missing.productCode)!!
            AssistantMessageWithAsked(
                list("Where would you like the ${p.name}: at ${shop.business.name}, or should we come to your home?", "Choose where", listOf(
                    ListRow(ListPick.id(Field.PLACE, missing.itemIndex, "SHOP"), "At the shop", shop.business.name),
                    ListRow(ListPick.id(Field.PLACE, missing.itemIndex, "HOME"), "At my home", if (shop.areas.isNotEmpty()) "In ${areasText()}" else null),
                ), p),
                Asked(Field.PLACE, missing.itemIndex),
            )
        }
        is Missing.Slot -> {
            val p = shop.product(missing.productCode)!!
            val head = when {
                missing.taken -> "Sorry, that time isn't free any more. "
                missing.fullDay != null -> "Sorry, we're fully booked on ${missing.fullDay.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMM", java.util.Locale.ENGLISH))}. "
                else -> ""
            }
            AssistantMessageWithAsked(
                list(say(MessageKey.ASK_TIME, mapOf("sorry" to head, "product" to p.name, "duration" to duration(p.minutes))), "Choose a time",
                    missing.offered.map { ListRow(ListPick.id(Field.SLOT, missing.itemIndex, it.toString()), Slots.label(it)) }, p,
                    moreHint = "Or type another day, like \"Saturday\"."),
                Asked(Field.SLOT, missing.itemIndex),
            )
        }
        is Missing.Detail -> {
            val p = shop.product(missing.productCode)!!
            AssistantMessageWithAsked(
                TextReply(say(MessageKey.ASK_DETAIL, mapOf("product" to p.name, "detail" to missing.name.lowercase())), ReplyTopic(productId = p.id)),
                Asked(Field.DETAIL, missing.itemIndex, option = missing.name),
            )
        }
        Missing.Location -> {
            val head = if (again) "Sorry, I couldn't read that address. " else ""
            val where = when {
                shop.nationwide && shop.areas.isNotEmpty() -> " We deliver ourselves to ${areasText()}; anywhere else in Ghana goes by bus."
                shop.nationwide -> ""
                else -> " We deliver to ${areasText()}."
            }
            AssistantMessageWithAsked(
                TextReply(say(MessageKey.ASK_ADDRESS, mapOf("sorry" to head, "areas" to where))),
                Asked(Field.LOCATION),
            )
        }
        is Missing.NotServed -> if (missing.homeVisit) AssistantMessageWithAsked(
            TextReply(
                "Sorry, we only do home visits in ${areasText()}, so we can't come to ${missing.place.take(60)}. " +
                    "Please send an address in one of those areas, or come to ${shop.business.name} instead (say \"at the shop\").",
            ),
            Asked(Field.LOCATION),
        ) else AssistantMessageWithAsked(
            TextReply(
                "Sorry, ${shop.business.name} only delivers to ${areasText()}, so we can't deliver to ${missing.place.take(60)}. " +
                    "Please send an address in one of those areas, or say \"talk to the seller\" and they'll help you.",
            ),
            Asked(Field.LOCATION),
        )
    }

    /**
     * What to offer instead of a sold-out choice: the last option that has other values in stock with the other
     * choices kept (other sizes in this colour), working back to the first; then any value of the first option still
     * in stock. Returns the option's index and its values, or null when nothing of this product is left.
     */
    private fun alternatives(p: ShopProduct, chosen: List<String>): Pair<Int?, List<String>> {
        val inStock = p.variants.filter { p.canSell(it) }
        for (k in p.optionNames.indices.reversed()) {
            val values = inStock.filter { v -> v.values.indices.all { it == k || v.values[it].equals(chosen.getOrNull(it), ignoreCase = true) } }
                .map { it.values[k] }.distinct()
            if (values.isNotEmpty()) return k to values
        }
        val first = inStock.mapNotNull { it.values.firstOrNull() }.distinct()
        return if (first.isNotEmpty()) 0 to first else null to emptyList()
    }

    /** "colour, size, " for the shop's products: the options a customer can change, for [askWhatToChange]. */
    private fun changeable(): String =
        shop.products.flatMap { it.optionNames }.map(String::lowercase).distinct().take(3).joinToString("") { "$it, " }

    /** ", and in what colour and size" for [Missing.Unclear], from the options the shop's products have. */
    private fun unclearOptions(): String {
        val names = shop.products.flatMap { it.optionNames }.map(String::lowercase).distinct().take(2)
        return if (names.isEmpty()) "" else ", and in what ${names.joinToString(" and ")}"
    }

    /** "Osu (GHS 20), Madina (GHS 25) and Tema (GHS 30)": the shop's own areas with their fees, from the database. */
    private fun areasText(): String {
        val names = shop.areas.take(10).map { "${it.name} (${money(it.feeMinor)})" }
        val more = if (shop.areas.size > 10) " and more" else ""
        return when (names.size) {
            0 -> "no areas yet"
            1 -> names[0] + more
            else -> names.dropLast(1).joinToString(", ") + (if (more.isEmpty()) " and " + names.last() else ", " + names.last() + more)
        }
    }

    fun orderStatus(orders: List<OrderView>): TextReply {
        if (orders.isEmpty()) return TextReply("I can't find any orders from you yet. What would you like to order?")
        return TextReply(
            orders.joinToString("\n\n") { o ->
                "Order from ${o.createdAt.toString().take(10)}: ${o.lines.joinToString(", ") { line(it) }}\n" +
                    (o.scheduledAt?.let { "Booked for ${Slots.range(it, o.scheduledEnd!!)}\n" } ?: "") +
                    "Total ${money(o.totalMinor)} — ${statusText(o.status)}"
            },
            ReplyTopic(orderId = orders.first().id),
        )
    }

    fun greet(): TextReply = TextReply(
        say(MessageKey.GREETING, mapOf("bot" to (shop.voice.botName?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it, the assistant" } ?: "the order assistant"))),
    )

    fun offTopic(): TextReply = TextReply(say(MessageKey.OFF_TOPIC))

    /** P4.1: a voice note with no words we could make out (silence, noise). */
    fun voiceUnclear(): TextReply = TextReply(say(MessageKey.VOICE_UNCLEAR))

    /** SEC.8: the customer sent more than the rate limit allows; no LLM call is made. */
    fun busy(): TextReply = TextReply(say(MessageKey.BUSY))

    /** P4.1: a voice note longer than we listen to (app.voice.max-bytes). */
    fun voiceTooLong(): TextReply = TextReply(say(MessageKey.VOICE_TOO_LONG))

    /** P4.1: listening is turned off (app.voice.enabled), or P9.5a: the plan has no voice or the seller switched it off. */
    fun voiceOff(): TextReply = TextReply(say(MessageKey.VOICE_OFF))

    /** P9.5a: the plan stopped the assistant (allowance used up, or the trial or period ended); no LLM call is made. */
    fun sellerWillReply(): TextReply = TextReply(say(MessageKey.SELLER_WILL_REPLY))

    fun handOff(): TextReply {
        val closed = if (!shop.isOpen) OpenHours.nextOpening(shop.hours, shop.now)?.let { " We're closed now and open again ${openingText(it)}." } ?: "" else ""
        return TextReply(say(MessageKey.HAND_OFF, mapOf("closed" to closed)))
    }

    /** Phase C.7: the customer's photo shows [product]; its price, options and stock come from the database. */
    fun photoMatch(product: ShopProduct): TextReply {
        val facts = productFacts(product).content.removePrefix("${product.name}: ")
        return TextReply(say(MessageKey.PHOTO_MATCH, mapOf("product" to product.name, "facts" to facts)), ReplyTopic(productId = product.id))
    }

    /** Phase C.7: a photo we couldn't place: the likely products first, or every product, to tap. */
    fun whichProduct(candidates: List<String>): AssistantMessageBase {
        // The model's guesses first, then the rest of the shop: one weak guess alone isn't much of a choice.
        val likely = candidates.mapNotNull(shop::product)
        val rows = (likely + shop.products.filter { it !in likely })
            .map { p -> ListRow(ListPick.id(Field.PRODUCT, 0, p.code), p.name, money(p.priceMinor)) }
        return list(say(MessageKey.PHOTO_UNSURE), "Choose item", rows, moreHint = "Or type its name if it's something else.")
    }

    /** Deterministic product facts, used when the LLM's answer fails the output guardrail. */
    fun productFacts(product: ShopProduct?): TextReply {
        if (product == null) {
            return TextReply(
                "Here's what we have:\n" + shop.products.joinToString("\n") { "• ${it.name}: ${money(it.priceMinor)}${if (!it.onSale) " (sold out)" else ""}" },
            )
        }
        val options = product.options.joinToString("; ") { "${it.name.lowercase()}: ${it.values.joinToString(", ")}" }
        val stock = sellingFacts(product, currency).replaceFirstChar(Char::uppercase) + "."
        return TextReply("${product.name}: ${money(product.priceMinor)}. ${options.ifEmpty { "" }}${if (options.isNotEmpty()) ". " else ""}$stock", ReplyTopic(productId = product.id))
    }

    /**
     * Phase I.5: what the customer is told when the seller changes their order in the console. Amounts and statuses
     * come from the database; only the cancel reason is the seller's own words.
     */
    fun sellerUpdate(order: OrderView, reason: String? = null): TextReply {
        val items = order.lines.joinToString(", ") { line(it) }
        val text = when (order.status) {
            OrderStatus.OUT_FOR_DELIVERY -> say(MessageKey.ON_THE_WAY, mapOf("items" to items,
                "bus" to if (order.deliveryByBus) " It's going by bus: please pay the bus fare when you collect it." else ""))
            OrderStatus.DELIVERED -> say(MessageKey.DELIVERED, mapOf("items" to items))
            OrderStatus.CANCELLED -> say(MessageKey.CANCELLED, mapOf("items" to items,
                "reason" to (reason?.trim()?.takeIf { it.isNotEmpty() }?.let { " Reason: $it." } ?: "")))
            else -> "Your order ($items) is now ${statusText(order.status)}."
        }
        return TextReply(text, ReplyTopic(orderId = order.id))
    }

    /** Phase I.5: the seller recorded money they received for this order. */
    fun paymentReceived(order: OrderView, amountMinor: Long, paidSoFarMinor: Long): TextReply {
        val left = order.totalMinor - paidSoFarMinor
        val rest = if (left > 0) "${money(left)} is left to pay." else "Your order is fully paid."
        return TextReply(say(MessageKey.PAYMENT_RECEIVED, mapOf("amount" to money(amountMinor), "left" to rest)), ReplyTopic(orderId = order.id))
    }

    /**
     * Phase I.7: the seller's nudge for a price the customer hasn't confirmed. Same buttons as [proposal], so a tap
     * confirms through the bot; the total comes from the order.
     */
    fun followUp(order: OrderView): ButtonsReply = ButtonsReply(
        say(MessageKey.FOLLOW_UP, mapOf("items" to order.lines.joinToString(", ") { line(it) },
            "total" to money(order.totalMinor) + if (order.deliveryByBus) " (plus the bus fare, paid on arrival)" else "")),
        listOf(
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CONFIRM, order.id), "Yes, confirm"),
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CHANGE, order.id), "Change something"),
        ),
        ReplyTopic(orderId = order.id),
    )

    /** "Ready in 2 days" / "Pre-order: arrives in about 14 days" for a line, from the product's terms; null for stock items. */
    private fun timing(p: ShopProduct): String? = when (p.mode) {
        SellingMode.MADE_TO_ORDER -> p.selling.leadDays?.let { "Made to order: ${readyIn(it)}" }
        SellingMode.PRE_ORDER -> "Pre-order: ${arrives(p.selling)}"
        else -> null
    }

    /** The deposit percent when every pre-order line has the same one, for the proposal. */
    private fun depositPercent(order: OrderView): Int? = order.lines.mapNotNull { l -> l.productId?.let(shop::product) }
        .filter { it.mode == SellingMode.PRE_ORDER && it.selling.depositPercent > 0 }.map { it.selling.depositPercent }.distinct().singleOrNull()

    private fun line(l: OrderLineView): String = "${l.qty} × ${l.productName}" + (l.choice?.let { " ($it)" } ?: "")

    private fun statusText(status: OrderStatus) = when (status) {
        OrderStatus.PENDING_CONFIRMATION -> "waiting for your confirmation"
        OrderStatus.CONFIRMED -> "confirmed, waiting for payment"
        OrderStatus.PART_PAID -> "part paid"
        OrderStatus.PAID -> "paid"
        OrderStatus.OUT_FOR_DELIVERY -> "out for delivery"
        OrderStatus.DELIVERED -> "delivered"
        OrderStatus.CANCELLED -> "cancelled"
    }

    private fun list(text: String, label: String, rows: List<ListRow>, product: ShopProduct? = null, moreHint: String? = null): AssistantMessageBase {
        if (rows.isEmpty()) return TextReply(text, ReplyTopic(productId = product?.id))
        val shown = rows.take(10).map { it.copy(title = it.title.take(24), description = it.description?.take(72)) }
        val hint = (moreHint ?: if (rows.size > 10) "Or type it if you don't see it." else null)?.ifEmpty { null }
        return ListReply(
            listOfNotNull(text, hint).joinToString("\n"), label.take(20),
            listOf(ListSection(label.take(24), shown)), ReplyTopic(productId = product?.id),
        )
    }
}

/** "in stock" / "made to order, ready in 2 days; 6 or more: GHS 20 each": a product's selling terms in words, from the database. */
fun sellingFacts(p: ShopProduct, currency: String): String {
    val state = when (p.mode) {
        SellingMode.STOCK -> if (p.onSale) "in stock" else "sold out"
        SellingMode.ONE_OFF -> if (p.onSale) "one of a kind, available" else "sold (it was one of a kind)"
        SellingMode.MADE_TO_ORDER -> "made to order" + (p.selling.leadDays?.let { ", ${readyIn(it)}" } ?: "") +
            (if (p.leftToday == 0) ", fully booked for today" else "")
        SellingMode.PRE_ORDER -> "pre-order, ${arrives(p.selling)}" +
            (if (p.selling.depositPercent > 0) ", ${p.selling.depositPercent}% deposit first" else "")
        SellingMode.SERVICE -> "a service, about ${duration(p.minutes)}, " + when (p.selling.serviceAt) {
            com.orderassistant.shop.ServiceAt.SHOP -> "done at the shop"
            com.orderassistant.shop.ServiceAt.HOME -> "done at the customer's home"
            com.orderassistant.shop.ServiceAt.BOTH -> "at the shop or at the customer's home"
        } + ", booked for a free time"
    }
    val breaks = p.selling.priceBreaks.joinToString("") { "; ${it.minQty} or more: ${Money.format(it.priceMinor, currency)} each" }
    return state + breaks
}

/** "45 minutes" / "1 hour" / "2 hours 30 minutes". */
fun duration(minutes: Int): String {
    val h = minutes / 60; val m = minutes % 60
    val hours = when (h) { 0 -> null; 1 -> "1 hour"; else -> "$h hours" }
    val mins = if (m == 0) null else "$m minutes"
    return listOfNotNull(hours, mins).joinToString(" ").ifEmpty { "0 minutes" }
}

private fun readyIn(days: Int) = when (days) {
    0 -> "ready the same day"
    1 -> "ready the next day"
    else -> "ready in $days days"
}

private fun arrives(s: com.orderassistant.shop.Selling): String = when {
    s.arrivesOn != null -> "arrives around ${s.arrivesOn.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.ENGLISH))}"
    s.arrivesInDays != null -> "arrives in about ${s.arrivesInDays} days"
    else -> "arrival date to be confirmed"
}

typealias AssistantMessageBase = com.embabel.chat.AssistantMessage

/** A clarifying reply and the question it asks, saved so the next message can be read as its answer. */
data class AssistantMessageWithAsked(val reply: AssistantMessageBase, val asked: Asked?)
