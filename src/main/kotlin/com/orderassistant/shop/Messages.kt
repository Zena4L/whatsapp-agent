package com.orderassistant.shop

/** How the assistant's own answers sound (Phase C.5). Tone and language steer only the LLM's answers to questions. */
enum class Tone(val label: String, val prompt: String) {
    FRIENDLY("Friendly", "friendly and warm"),
    POLITE("Polite", "polite and a little formal"),
    PLAYFUL("Playful", "playful and light, like chatting with a regular customer"),
}

enum class EmojiLevel(val label: String) { NONE("None"), SOME("A few") }

enum class ReplyLanguage(val label: String) { ENGLISH("Always simple English"), MATCH("The customer's language (English, Twi or Pidgin)") }

/**
 * The seller's voice settings (Phase C.5), stored in `business.voice`. Missing keys take the defaults. The bot name and
 * sign-off are the seller's words, used as written.
 */
data class BotVoice(
    val botName: String? = null,
    val tone: Tone = Tone.FRIENDLY,
    val emoji: EmojiLevel = EmojiLevel.SOME,
    val language: ReplyLanguage = ReplyLanguage.ENGLISH,
    /** Added to the end of confirmations ("Medaase! – Ama"). */
    val signOff: String? = null,
) {
    companion object {
        const val MAX_NAME = 30
        const val MAX_SIGN_OFF = 60
    }
}

/** A group of messages on the Messages page. */
enum class MessageGroup(val label: String) { CHAT("Chatting"), ORDER("Ordering"), AFTER("After the order") }

/**
 * Every customer message a seller can reword (Phase C.5). The default is today's wording; `{name}` placeholders are
 * filled in code from the database ([placeholders] lists the ones a message may use, [required] the ones it must
 * keep, so prices, totals and payment details always come from code). Lists, buttons and rare edge cases stay in code.
 */
enum class MessageKey(
    val group: MessageGroup,
    val label: String,
    val default: String,
    val placeholders: Map<String, String>,
    val required: Set<String> = emptySet(),
) {
    GREETING(MessageGroup.CHAT, "Greeting",
        "Hi! I'm {bot} for {shop}. I can help you order, check prices and stock, or check on an order. What would you like?",
        mapOf("bot" to "the order assistant", "shop" to "Ama's Closet")),
    OFF_TOPIC(MessageGroup.CHAT, "Off-topic message",
        "Sorry, I can only help with {shop}: orders, prices, stock and delivery. What would you like to order?",
        mapOf("shop" to "Ama's Closet")),
    UNCLEAR(MessageGroup.CHAT, "Didn't understand",
        "Sorry, I didn't quite get that. Which item would you like{options}?",
        mapOf("options" to ", and in what colour and size")),
    VOICE_UNCLEAR(MessageGroup.CHAT, "Voice note not clear",
        "Sorry, I couldn't make out that voice note. Could you send it again, or type your order?", emptyMap()),
    PHOTO_MATCH(MessageGroup.CHAT, "A photo of one of your products",
        "That looks like our {product}. {facts} Would you like to order it?",
        mapOf("product" to "Maxi dress", "facts" to "GHS 270. Colour: red, blue; size: S, M, L. In stock."), setOf("facts")),
    PHOTO_UNSURE(MessageGroup.CHAT, "A photo the assistant can't place",
        "Thanks for the photo! Which of our items is it?", emptyMap()),
    VOICE_OFF(MessageGroup.CHAT, "Voice notes off",
        "Sorry, I can't listen to voice notes right now. Please type your order and I'll help right away.", emptyMap()),
    VOICE_TOO_LONG(MessageGroup.CHAT, "Voice note too long",
        "Sorry, that voice note is too long for me. Could you send a shorter one, or type your order?", emptyMap()),
    SELLER_WILL_REPLY(MessageGroup.CHAT, "You'll reply yourself (AI replies used up)",
        "{shop} will reply to you shortly.", mapOf("shop" to "Ama's Closet")),
    BUSY(MessageGroup.CHAT, "Too many messages at once",
        "Give me a moment, I'm catching up on your messages. Send your next one in a minute and I'll answer it.", emptyMap()),
    HAGGLE_FIXED(MessageGroup.CHAT, "Asked for a lower price",
        "Sorry, our prices are fixed, so that's already our best price.{deals} Would you like to go ahead?",
        mapOf("deals" to " For Kente tote bag: Buy 6 or more and pay GHS 100 each.")),
    HAND_OFF(MessageGroup.CHAT, "Passed to you",
        "I've passed your message to {shop}.{closed} They will reply to you here soon.",
        mapOf("shop" to "Ama's Closet", "closed" to " We're closed now and open again tomorrow at 09:00.")),

    ASK_ADDRESS(MessageGroup.ORDER, "Asking for the address",
        "{sorry}What's your delivery address?{areas} Please include the town and a landmark (e.g. Adum, near Kejetia market, Kumasi), or send your location 📍.",
        mapOf("sorry" to "", "areas" to " We deliver to Osu (GHS 20) and Madina (GHS 25).")),
    ASK_DETAIL(MessageGroup.ORDER, "Asking for a custom detail",
        "For the {product}, please send the {detail}. I'll use your words exactly as you write them.",
        mapOf("product" to "Birthday cake", "detail" to "message on the cake"), setOf("detail")),
    ASK_FULFILMENT(MessageGroup.ORDER, "Delivery or pickup?",
        "Would you like it delivered, or will you pick it up at {pickup}?",
        mapOf("pickup" to "Ama's Closet, Oxford Street, Osu"), setOf("pickup")),
    ASK_TIME(MessageGroup.ORDER, "Asking for a booking time",
        "{sorry}When would you like the {product}? It takes {duration}.",
        mapOf("sorry" to "", "product" to "Knotless braids", "duration" to "3 hours")),
    BELOW_MINIMUM(MessageGroup.ORDER, "Under the minimum order",
        "Our minimum order is {minimum}, and your items come to {subtotal}. What else would you like to add?",
        mapOf("minimum" to "GHS 100", "subtotal" to "GHS 60"), setOf("minimum")),
    PROPOSAL(MessageGroup.ORDER, "The order to confirm",
        "Here is your order:\n{order}\nShall I confirm it?",
        mapOf("order" to "• 1 × Maxi dress (red, size M) — GHS 270\nDeliver to: Osu\nDelivery: GHS 20\nTotal: GHS 290"), setOf("order")),
    CHANGE(MessageGroup.ORDER, "Changing the order",
        "Sure. What would you like to change? You can change the item, {options}quantity or delivery place.",
        mapOf("options" to "colour, size, ")),

    CONFIRMED(MessageGroup.AFTER, "Order confirmed",
        "Your order is confirmed ✅ Total: {total}.{pickup}{payment}{closed} Thank you!",
        mapOf("total" to "GHS 290", "pickup" to "", "payment" to " You can pay by MTN MoMo to 0241234567 (Ama Mensah).", "closed" to ""),
        setOf("total", "payment")),
    BOOKING_CONFIRMED(MessageGroup.AFTER, "Booking confirmed",
        "Your booking is confirmed ✅ {when}, {where}. Total: {total}.{payment}{closed} Thank you!",
        mapOf("when" to "Sat 9 Jan, 10:00–13:00", "where" to "at Ama's Closet", "total" to "GHS 300",
            "payment" to " You can pay by MTN MoMo to 0241234567 (Ama Mensah).", "closed" to ""),
        setOf("when", "total", "payment")),
    FOLLOW_UP(MessageGroup.AFTER, "Reminder for an unconfirmed order",
        "Hi! Your order from {shop} is still waiting: {items}, total {total}. Would you like us to confirm it?",
        mapOf("shop" to "Ama's Closet", "items" to "1 × Maxi dress (red, size M)", "total" to "GHS 290"), setOf("total")),
    ON_THE_WAY(MessageGroup.AFTER, "Order on its way",
        "Good news: your order ({items}) from {shop} is on its way.{bus}",
        mapOf("items" to "1 × Maxi dress (red, size M)", "shop" to "Ama's Closet", "bus" to "")),
    DELIVERED(MessageGroup.AFTER, "Order delivered",
        "Your order ({items}) is marked as delivered. Thank you for buying from {shop}!",
        mapOf("items" to "1 × Maxi dress (red, size M)", "shop" to "Ama's Closet")),
    CANCELLED(MessageGroup.AFTER, "Order cancelled",
        "Sorry, {shop} has cancelled your order ({items}).{reason} Message us here if you have any questions.",
        mapOf("shop" to "Ama's Closet", "items" to "1 × Maxi dress (red, size M)", "reason" to " Reason: out of stock.")),
    PAYMENT_RECEIVED(MessageGroup.AFTER, "Payment received",
        "{shop} has received {amount} for your order. Thank you! {left}",
        mapOf("shop" to "Ama's Closet", "amount" to "GHS 100", "left" to "GHS 190 is left to pay."), setOf("amount", "left"));

    companion object {
        fun of(name: String): MessageKey? = entries.firstOrNull { it.name == name }
    }
}

/** Fills and checks message templates. Pure code; the seller's text is never sent to the LLM. */
object Messages {
    const val MAX_LENGTH = 600
    private val placeholder = Regex("\\{([a-zA-Z]+)}")
    private val emoji = Regex("[\\x{1F300}-\\x{1FAFF}\\x{2600}-\\x{27BF}]\\x{FE0F}?")

    /** Why [text] can't be saved for [key], or null when it can. */
    fun problem(key: MessageKey, text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return "Write the message, or reset it to the default."
        if (t.length > MAX_LENGTH) return "Keep it under $MAX_LENGTH characters."
        val used = placeholder.findAll(t).map { it.groupValues[1] }.toSet()
        val unknown = used - key.placeholders.keys
        if (unknown.isNotEmpty()) {
            val allowed = key.placeholders.keys.joinToString(", ") { "{$it}" }.ifEmpty { "none" }
            return "{${unknown.first()}} isn't something this message can fill in. You can use: $allowed."
        }
        val missing = key.required - used
        if (missing.isNotEmpty()) return "Keep {${missing.first()}}: it's filled in from your shop's records, so the customer sees the right ${missing.first()}."
        if (t.count { it == '{' } != t.count { it == '}' }) return "A { or } is unmatched. Placeholders look like {shop}."
        // SEC.8: amounts, payment numbers and "paid" come from the shop's records, never from a template's own words,
        // so a reworded message can't show a wrong price, a different MoMo number or a payment that didn't happen.
        val own = placeholder.replace(t, " ")
        if (com.orderassistant.agent.PriceClaimGuardRail.amountsMinor(own).isNotEmpty())
            return "Don't write amounts here: prices and totals are filled in from your records."
        if (longNumber.containsMatchIn(own))
            return "Don't write phone or MoMo numbers here: set them in Settings, so they're right everywhere."
        if (key != MessageKey.PAYMENT_RECEIVED && paidClaim.containsMatchIn(own))
            return "This message can't say a payment was received: only a recorded payment can."
        return null
    }

    /** Nine or more digits, allowing spaces and dashes: a phone or mobile-money number. */
    private val longNumber = Regex("(?:[0-9][\\s-]?){9,}")
    private val paidClaim = Regex(
        "\\b((you have|you've|has been|is|are) (fully |already )?paid|paid in full|payment (has been |was |is )?(received|confirmed)|received (your |the )?(payment|money))\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * The text a customer would get for [key], for the Messages page preview: the seller's [text] (or the default, without
     * emoji when they're off) filled with sample values, the shop name and the voice's bot name and sign-off.
     */
    fun preview(key: MessageKey, text: String?, shopName: String, voice: BotVoice): String {
        val base = text?.trim()?.ifEmpty { null } ?: if (voice.emoji == EmojiLevel.NONE) stripEmoji(key.default) else key.default
        val bot = voice.botName?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it, the assistant" }
        val values = key.placeholders + mapOf("shop" to shopName) + (bot?.let { mapOf("bot" to it) } ?: emptyMap())
        val signOff = voice.signOff?.trim()?.takeIf { it.isNotEmpty() && key in SIGNED }?.let { " $it" } ?: ""
        return fill(base, values) + signOff
    }

    /** The messages the seller's sign-off is added to. */
    val SIGNED = setOf(MessageKey.CONFIRMED, MessageKey.BOOKING_CONFIRMED)

    /** [text] with its placeholders replaced by [values]; unknown ones are left out. */
    fun fill(text: String, values: Map<String, String>): String = placeholder.replace(text) { values[it.groupValues[1]] ?: "" }

    /** [text] without emoji: one between sentences becomes a full stop ("confirmed ✅ Total" → "confirmed. Total"). */
    fun stripEmoji(text: String): String = text
        .replace(Regex(" *${emoji.pattern} +(?=[A-Z])"), ". ")
        .replace(Regex(" *${emoji.pattern}"), "")
        .replace(Regex(" {2,}"), " ").trim()
}

/** A shop's voice settings and reworded messages, together. */
data class Wording(val voice: BotVoice = BotVoice(), val messages: Map<MessageKey, String> = emptyMap())
