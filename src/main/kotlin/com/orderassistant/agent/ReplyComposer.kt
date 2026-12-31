package com.orderassistant.agent

import com.orderassistant.domain.OrderStatus
import com.orderassistant.shop.ConfirmResult
import com.orderassistant.shop.Money
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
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

    fun proposal(order: OrderView): ButtonsReply = ButtonsReply(
        buildString {
            appendLine("Here is your order:")
            order.lines.forEach { appendLine("• ${line(it)} — ${money(it.unitPriceMinor * it.qty)}") }
            appendLine("Deliver to: ${order.deliveryLocation}${order.deliveryTimeText?.let { " ($it)" } ?: ""}")
            if (order.deliveryByBus) {
                if (order.deliveryFeeMinor > 0) appendLine("Sent by bus: ${money(order.deliveryFeeMinor)} to take it to the bus station")
                else appendLine("Sent by bus: we take it to the bus station for free")
                appendLine("Total: ${money(order.totalMinor)}")
                appendLine("You pay the bus or driver when it arrives (not included).")
            } else {
                appendLine("Delivery: ${money(order.deliveryFeeMinor)}")
                appendLine("Total: ${money(order.totalMinor)}")
            }
            append("Shall I confirm it?")
        },
        listOf(
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CONFIRM, order.id), "Yes, confirm"),
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CHANGE, order.id), "Change something"),
        ),
        ReplyTopic(orderId = order.id),
    )

    fun confirmResult(result: ConfirmResult): TextReply = when (result) {
        is ConfirmResult.Confirmed -> TextReply(
            "Your order is confirmed ✅ Total: ${money(result.order.totalMinor)}" +
                "${if (result.order.deliveryByBus) " (plus the bus fare, paid on arrival)" else ""}. ${shop.business.name} will send you payment details shortly. Thank you!",
            ReplyTopic(orderId = result.order.id),
        )
        is ConfirmResult.AlreadyConfirmed -> TextReply(
            "This order is already confirmed (total ${money(result.order.totalMinor)}).", ReplyTopic(orderId = result.order.id),
        )
        is ConfirmResult.OutOfStock -> TextReply(
            "Sorry, ${result.unavailable.joinToString(" and ") { line(it) }} just sold out, so I couldn't confirm. " +
                "Would you like a different colour or size?",
            ReplyTopic(orderId = result.order.id),
        )
        is ConfirmResult.NotPending -> TextReply("That order was replaced by a newer one. Please confirm the latest order I sent.")
        ConfirmResult.NotFound -> TextReply("I couldn't find that order. What would you like to order?")
    }

    fun askWhatToChange(order: OrderView?): TextReply = TextReply(
        "Sure. What would you like to change? You can change the item, colour, size, quantity or delivery place.",
        ReplyTopic(orderId = order?.id),
    )

    /** Asks about exactly one missing thing (P3.4 clarify), with tap-to-choose options where there are any. */
    fun clarify(missing: Missing, again: Boolean = false): AssistantMessageWithAsked = when (missing) {
        Missing.Unclear -> AssistantMessageWithAsked(
            TextReply("Sorry, I didn't quite get that. Which item would you like, and in what colour and size?"), null,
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
        is Missing.Colour -> {
            val p = shop.product(missing.productCode)!!
            val inStock = p.colours.filter { c -> p.variants.any { it.colour == c && it.available > 0 } }
            AssistantMessageWithAsked(
                list("Which colour of the ${p.name}?", "Choose colour", inStock.map { ListRow(ListPick.id(Field.COLOUR, missing.itemIndex, it), it) }, p),
                Asked(Field.COLOUR, missing.itemIndex),
            )
        }
        is Missing.Size -> {
            val p = shop.product(missing.productCode)!!
            val inStock = p.sizes.filter { s -> p.variants.any { it.size == s && it.available > 0 } }
            AssistantMessageWithAsked(
                list("Which size of the ${p.name}?", "Choose size", inStock.map { ListRow(ListPick.id(Field.SIZE, missing.itemIndex, it), it) }, p),
                Asked(Field.SIZE, missing.itemIndex),
            )
        }
        is Missing.Stock -> {
            val p = shop.product(missing.productCode)!!
            val what = listOfNotNull(missing.colour, missing.size?.let { "size $it" }).joinToString(", ")
            val head = if (missing.available > 0) "We only have ${missing.available} of the ${p.name} ($what) left."
                else "Sorry, the ${p.name}${if (what.isNotEmpty()) " ($what)" else ""} is sold out."
            // Offer the dimension that still has stock: other sizes in this colour, else other colours.
            val sizes = p.variants.filter { it.colour == missing.colour && it.available > 0 }.mapNotNull { it.size }.distinct()
            val reply = if (p.sizes.isNotEmpty() && sizes.isNotEmpty()) {
                AssistantMessageWithAsked(
                    list("$head Which size instead?", "Choose size", sizes.map { ListRow(ListPick.id(Field.SIZE, missing.itemIndex, it), it) }, p),
                    Asked(Field.SIZE, missing.itemIndex),
                )
            } else {
                val colours = p.colours.filter { c -> p.variants.any { it.colour == c && it.available > 0 } }
                if (colours.isNotEmpty()) AssistantMessageWithAsked(
                    list("$head Which colour instead?", "Choose colour", colours.map { ListRow(ListPick.id(Field.COLOUR, missing.itemIndex, it), it) }, p),
                    Asked(Field.COLOUR, missing.itemIndex),
                ) else AssistantMessageWithAsked(TextReply("$head Would you like something else?", ReplyTopic(productId = p.id)), Asked(Field.PRODUCT, missing.itemIndex))
            }
            reply
        }
        Missing.Location -> {
            val head = if (again) "Sorry, I couldn't read that address. " else ""
            val where = when {
                shop.nationwide && shop.areas.isNotEmpty() -> " We deliver ourselves to ${areasText()}; anywhere else in Ghana goes by bus."
                shop.nationwide -> ""
                else -> " We deliver to ${areasText()}."
            }
            AssistantMessageWithAsked(
                TextReply(
                    "${head}What's your delivery address?$where Please include the town and a landmark " +
                        "(e.g. Adum, near Kejetia market, Kumasi), or send your location 📍.",
                ),
                Asked(Field.LOCATION),
            )
        }
        is Missing.NotServed -> AssistantMessageWithAsked(
            TextReply(
                "Sorry, ${shop.business.name} only delivers to ${areasText()}, so we can't deliver to ${missing.place.take(60)}. " +
                    "Please send an address in one of those areas, or say \"talk to the seller\" and they'll help you.",
            ),
            Asked(Field.LOCATION),
        )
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
                    "Total ${money(o.totalMinor)} — ${statusText(o.status)}"
            },
            ReplyTopic(orderId = orders.first().id),
        )
    }

    fun greet(): TextReply = TextReply(
        "Hi! I'm the order assistant for ${shop.business.name}. I can help you order, check prices and stock, " +
            "or check on an order. What would you like?",
    )

    fun offTopic(): TextReply = TextReply(
        "Sorry, I can only help with ${shop.business.name}: orders, prices, stock and delivery. What would you like to order?",
    )

    /** P4.1: a voice note with no words we could make out (silence, noise). */
    fun voiceUnclear(): TextReply = TextReply(
        "Sorry, I couldn't make out that voice note. Could you send it again, or type your order?",
    )

    /** P4.1: a voice note longer than we listen to (app.voice.max-bytes). */
    fun voiceTooLong(): TextReply = TextReply(
        "Sorry, that voice note is too long for me. Could you send a shorter one, or type your order?",
    )

    /** P4.1: listening is turned off for now (app.voice.enabled). */
    fun voiceOff(): TextReply = TextReply("Sorry, I can't listen to voice notes right now. Please type your order and I'll help right away.")

    fun handOff(): TextReply = TextReply("I've passed your message to ${shop.business.name}. They will reply to you here soon.")

    /** Deterministic product facts, used when the LLM's answer fails the output guardrail. */
    fun productFacts(product: ShopProduct?): TextReply {
        if (product == null) {
            return TextReply(
                "Here's what we have:\n" + shop.products.joinToString("\n") { "• ${it.name}: ${money(it.priceMinor)}${if (it.available() == 0) " (sold out)" else ""}" },
            )
        }
        val options = listOfNotNull(
            product.colours.takeIf { it.isNotEmpty() }?.let { "colours: ${it.joinToString(", ")}" },
            product.sizes.takeIf { it.isNotEmpty() }?.let { "sizes: ${it.joinToString(", ")}" },
        ).joinToString("; ")
        val stock = if (product.available() == 0) "Sold out at the moment." else "In stock."
        return TextReply("${product.name}: ${money(product.priceMinor)}. ${options.ifEmpty { "" }}${if (options.isNotEmpty()) ". " else ""}$stock", ReplyTopic(productId = product.id))
    }

    /**
     * Phase I.5: what the customer is told when the seller changes their order in the console. Amounts and statuses
     * come from the database; only the cancel reason is the seller's own words.
     */
    fun sellerUpdate(order: OrderView, reason: String? = null): TextReply {
        val items = order.lines.joinToString(", ") { line(it) }
        val text = when (order.status) {
            OrderStatus.OUT_FOR_DELIVERY -> "Good news: your order ($items) from ${shop.business.name} is on its way." +
                if (order.deliveryByBus) " It's going by bus: please pay the bus fare when you collect it." else ""
            OrderStatus.DELIVERED -> "Your order ($items) is marked as delivered. Thank you for buying from ${shop.business.name}!"
            OrderStatus.CANCELLED -> "Sorry, ${shop.business.name} has cancelled your order ($items)." +
                (reason?.trim()?.takeIf { it.isNotEmpty() }?.let { " Reason: $it." } ?: "") + " Message us here if you have any questions."
            else -> "Your order ($items) is now ${statusText(order.status)}."
        }
        return TextReply(text, ReplyTopic(orderId = order.id))
    }

    /** Phase I.5: the seller recorded money they received for this order. */
    fun paymentReceived(order: OrderView, amountMinor: Long, paidSoFarMinor: Long): TextReply {
        val left = order.totalMinor - paidSoFarMinor
        val rest = if (left > 0) " ${money(left)} is left to pay." else " Your order is fully paid."
        return TextReply("${shop.business.name} has received ${money(amountMinor)} for your order. Thank you!$rest", ReplyTopic(orderId = order.id))
    }

    /**
     * Phase I.7: the seller's nudge for a price the customer hasn't confirmed. Same buttons as [proposal], so a tap
     * confirms through the bot; the total comes from the order.
     */
    fun followUp(order: OrderView): ButtonsReply = ButtonsReply(
        "Hi! Your order from ${shop.business.name} is still waiting: ${order.lines.joinToString(", ") { line(it) }}, " +
            "total ${money(order.totalMinor)}${if (order.deliveryByBus) " (plus the bus fare, paid on arrival)" else ""}. " +
            "Would you like us to confirm it?",
        listOf(
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CONFIRM, order.id), "Yes, confirm"),
            ReplyButton(ButtonPress.id(ButtonPress.Kind.CHANGE, order.id), "Change something"),
        ),
        ReplyTopic(orderId = order.id),
    )

    private fun line(l: OrderLineView): String =
        "${l.qty} × ${l.productName}" + listOfNotNull(l.colour, l.size?.let { "size $it" }).joinToString(", ").let { if (it.isEmpty()) "" else " ($it)" }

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

typealias AssistantMessageBase = com.embabel.chat.AssistantMessage

/** A clarifying reply and the question it asks, saved so the next message can be read as its answer. */
data class AssistantMessageWithAsked(val reply: AssistantMessageBase, val asked: Asked?)
