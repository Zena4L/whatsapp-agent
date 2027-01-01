package com.orderassistant.shop

import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime

/** What the assistant does when a message comes in outside opening hours (Phase C.4). */
enum class AwayMode {
    /** Carry on as usual; confirmations say when the shop will handle the order. */
    TAKE_ORDERS,
    /** Reply with the away message only. */
    AWAY_MESSAGE,
    /** Pass the chat to the seller. */
    HAND_OFF,
}

/** What the assistant does when a customer asks for a lower price ("last price?"), Phase C.8. The LLM never discounts. */
enum class Haggling {
    /** A polite reply, written in code, that the prices are fixed (with any quantity prices the product has). */
    FIXED,
    /** Pass the chat to the seller, who can decide. */
    HAND_OFF,
}

/** How goods reach the customer. Services are set per product ([ServiceAt]). */
enum class Fulfilment { DELIVERY, PICKUP, BOTH }

/** How customers pay. Shown to the customer after they confirm; the money itself is never checked by the LLM. */
data class PaymentRules(
    val momoNetwork: String? = null,
    val momoNumber: String? = null,
    val momoName: String? = null,
    val payOnDelivery: Boolean = false,
    /** Bank name and account, as the seller typed them. */
    val bank: String? = null,
    /** Paid up front on every order (pre-orders use their own percent instead). */
    val depositPercent: Int = 0,
    /** Whether an order may go out before it is paid in full (P5.2a; default no). */
    val deliverBeforePaid: Boolean = false,
) {
    fun hasMomo(): Boolean = !momoNumber.isNullOrBlank()
    fun any(): Boolean = hasMomo() || payOnDelivery || !bank.isNullOrBlank()
}

/**
 * The seller's shop rules (Phase C.4), stored in `business.rules`. Every rule is applied in code ([com.orderassistant.agent.Router],
 * [com.orderassistant.agent.ShopBrain], [com.orderassistant.agent.ReplyComposer]); none is sent to the LLM as an instruction.
 * Opening hours are `business.opening_hours` ([ShopContext.hours]), shared with bookings.
 */
data class ShopRules(
    val away: AwayMode = AwayMode.TAKE_ORDERS,
    /** The seller's own words for [AwayMode.AWAY_MESSAGE], sent as written. */
    val awayMessage: String? = null,
    val payment: PaymentRules = PaymentRules(),
    /** Smallest order (items only, before delivery); 0 = none. */
    val minimumOrderMinor: Long = 0,
    /** "HH:mm": orders confirmed after it go out (or are ready) the next day. */
    val cutOff: String? = null,
    /** Orders under this total are confirmed without asking; null = always ask. */
    val autoConfirmBelowMinor: Long? = null,
    /** Words that pass the chat to the seller straight away ("refund", "complaint"). */
    val handOffWords: List<String> = emptyList(),
    /** Orders whose items come to this much or more go to the seller instead of a proposal; null = never. */
    val handOffAboveMinor: Long? = null,
    /** The same question asked this many times without an answer passes the chat to the seller. */
    val maxSameQuestion: Int = 2,
    val fulfilment: Fulfilment = Fulfilment.DELIVERY,
    /** Where customers collect orders and come for at-shop services. */
    val pickupAddress: String? = null,
    /** "Last price?" (Phase C.8). */
    val haggling: Haggling = Haggling.FIXED,
    /** P9.5a: the seller's switch for listening to voice notes; it works only on a plan with voice (Billing.voiceAllowed). */
    val voiceNotes: Boolean = true,
    /** P9.5a: the seller's switch for matching customers' photos to products. */
    val photos: Boolean = true,
) {
    fun cutOffTime(): LocalTime? = cutOff?.let { runCatching { LocalTime.parse(it) }.getOrNull() }

    /** The first hand-off word in [text] (whole words, case ignored), or null. */
    fun handOffWordIn(text: String): String? {
        val lower = text.lowercase()
        return handOffWords.firstOrNull { w -> Regex("(?<![\\p{L}\\p{N}])${Regex.escape(w.lowercase())}(?![\\p{L}\\p{N}])").containsMatchIn(lower) }
    }

    companion object {
        const val MAX_WORDS = 10
        const val MAX_AWAY_MESSAGE = 300
        const val MAX_TEXT = 120
    }
}

/** Opening hours as "open now?" and "opens next", in Ghana time. No hours set means always open. */
object OpenHours {
    fun isOpen(hours: List<DayHours>, now: Instant): Boolean {
        if (hours.isEmpty()) return true
        val t = LocalDateTime.ofInstant(now, Slots.ZONE)
        val day = hours.firstOrNull { it.day == t.dayOfWeek.value } ?: return false
        return !t.toLocalTime().isBefore(day.opens()) && t.toLocalTime().isBefore(day.closes())
    }

    /** When the shop next opens after [now] (within a week), or null without hours. */
    fun nextOpening(hours: List<DayHours>, now: Instant): LocalDateTime? {
        if (hours.isEmpty()) return null
        val t = LocalDateTime.ofInstant(now, Slots.ZONE)
        return (0L..7L).firstNotNullOfOrNull { d ->
            val date = t.toLocalDate().plusDays(d)
            hours.firstOrNull { it.day == date.dayOfWeek.value }?.let { date.atTime(it.opens()) }?.takeIf { it.isAfter(t) }
        }
    }
}
