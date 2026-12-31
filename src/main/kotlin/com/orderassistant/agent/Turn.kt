package com.orderassistant.agent

import com.orderassistant.delivery.Pin
import com.orderassistant.domain.Business
import com.orderassistant.domain.Customer
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.shop.Booking
import com.orderassistant.shop.ItemDetail
import com.orderassistant.shop.ShopContext
import com.orderassistant.whatsapp.NormalizedMessage
import java.util.UUID

/**
 * Which order field a clarifying question asked about. OPTION is one of the product's options and DETAIL one of its
 * custom details (Phase C.2), named in [Asked.option].
 */
enum class Field {
    PRODUCT, OPTION, LOCATION, DETAIL,

    /** A booking's time (Phase C.3); a list row's value is the local start, "2027-01-09T10:00". */
    SLOT,

    /** Where a service that can be done either way happens: SHOP or HOME. */
    PLACE,

    /** Delivery or pickup, when the shop offers both (Phase C.4): DELIVERY or PICKUP. */
    FULFIL;

    companion object {
        /**
         * The field and option a stored name stands for. COLOUR and SIZE were fields before Phase C.1; questions saved
         * and list rows sent then still read, as the "Colour" and "Size" options V10 made of them.
         */
        fun parse(name: String): Pair<Field, String?>? = when (name) {
            "COLOUR" -> OPTION to "Colour"
            "SIZE" -> OPTION to "Size"
            else -> entries.firstOrNull { it.name == name }?.let { it to null }
        }
    }
}

/**
 * The clarifying question we asked last: which field of which draft item ([itemIndex] is unused for LOCATION),
 * which option for an OPTION question, and how many times in a row we've asked it (so we never loop, see [ShopBrain]).
 */
data class Asked(val field: Field, val itemIndex: Int = 0, val times: Int = 1, val option: String? = null) {
    fun sameQuestion(other: Asked?) = other != null && other.field == field && other.itemIndex == itemIndex &&
        other.option.equals(option, ignoreCase = true)
}

/**
 * Per-conversation state kept between messages (table conversation_state): the order being put together,
 * and the location pin the customer sent for it, if any.
 */
data class ConversationState(
    val draft: CustomerIntent? = null,
    val asked: Asked? = null,
    val pin: Pin? = null,
    /** Custom details the customer gave for the draft's products ("Message on the cake"), word for word (Phase C.2). */
    val details: List<ItemDetail> = emptyList(),
    /** The booking's chosen time and place, for services (Phase C.3). */
    val booking: Booking = Booking(),
    /** Collect instead of delivery (Phase C.4); null until known. */
    val pickup: Boolean? = null,
)

/**
 * Everything one inbound message is handled with. Put on the blackboard by [AgentRunner] before the
 * message itself, so every action can read the business, the customer and the shop facts (P3.3).
 */
data class Turn(
    val business: Business,
    val customer: Customer,
    val message: NormalizedMessage,
    val messageLogId: UUID,
    val shop: ShopContext,
    val state: ConversationState,
    /** The product the customer is replying about ("this one", P3.5), shows in a photo or names by its code (Phase C.7), if any. */
    val referredProductCode: String? = null,
    /** Phase C.7: the product our latest message was about, a few minutes ago; "it" in a follow-up may mean it. */
    val focusProductCode: String? = null,
)

/** A tap on one of our reply buttons. Triggers [ShopActions.onButton] without any LLM call. */
data class ButtonPress(val kind: Kind, val orderId: UUID) {
    enum class Kind { CONFIRM, CHANGE }

    companion object {
        fun id(kind: Kind, orderId: UUID) = "${kind.name.lowercase()}:$orderId"

        fun parse(replyId: String?): ButtonPress? {
            val (k, id) = replyId?.split(":", limit = 2)?.takeIf { it.size == 2 } ?: return null
            val kind = Kind.entries.firstOrNull { it.name.equals(k, ignoreCase = true) } ?: return null
            return runCatching { ButtonPress(kind, UUID.fromString(id)) }.getOrNull()
        }
    }
}

/**
 * A tap on a row of one of our clarifying lists: fills [field] of draft item [itemIndex] with [value] (for OPTION,
 * the value of [option]). Option names never contain ":" (the console refuses them), so the id splits cleanly.
 */
data class ListPick(val field: Field, val itemIndex: Int, val value: String, val option: String? = null) {
    companion object {
        fun id(field: Field, itemIndex: Int, value: String, option: String? = null) =
            if (field == Field.OPTION) "pick:OPTION:$itemIndex:$option:$value" else "pick:${field.name}:$itemIndex:$value"

        fun parse(replyId: String?): ListPick? {
            val head = replyId?.split(":", limit = 3)?.takeIf { it.size == 3 && it[0] == "pick" } ?: return null
            val (field, legacyOption) = Field.parse(head[1]) ?: return null
            val rest = head[2].split(":", limit = if (field == Field.OPTION && legacyOption == null) 3 else 2)
            val index = rest[0].toIntOrNull() ?: return null
            return when {
                field != Field.OPTION -> rest.getOrNull(1)?.let { ListPick(field, index, it) }
                legacyOption != null -> rest.getOrNull(1)?.let { ListPick(field, index, it, legacyOption) }
                rest.size == 3 -> ListPick(field, index, rest[2], rest[1])
                else -> null
            }
        }
    }
}

enum class Route { PROPOSE_ORDER, CLARIFY, ANSWER_QUESTION, ORDER_STATUS, HAND_OFF, GREET, CONFIRM_ORDER, CHANGE_ORDER }

/** What is missing before an order can be proposed; [ShopActions.clarify] asks about exactly this one thing. */
sealed interface Missing {
    /** The message could not be understood well enough to act on. */
    data object Unclear : Missing
    data class Product(val itemIndex: Int, val mention: String?) : Missing
    /** No value yet for [option] of the product (its colour, length, storage...). */
    data class Option(val itemIndex: Int, val productCode: String, val option: String) : Missing
    /** The chosen variant ([values], one per option) is sold out or has fewer than asked; offer what is in stock. */
    data class Stock(val itemIndex: Int, val productCode: String, val values: List<String>, val available: Int) : Missing
    /** A made-to-order product's daily limit is reached, or fewer than asked are [left] today. */
    data class FullToday(val itemIndex: Int, val productCode: String, val left: Int) : Missing
    /** A service that can be done at the shop or at home: which? */
    data class ServicePlace(val itemIndex: Int, val productCode: String) : Missing
    /**
     * No time chosen for the booking yet, or the chosen one isn't free any more ([taken]). [offered] are the free
     * starts to list (local Ghana time); [day] is the day the customer named, when that day is full.
     */
    data class Slot(val itemIndex: Int, val productCode: String, val offered: List<java.time.LocalDateTime>, val taken: Boolean = false, val fullDay: java.time.LocalDate? = null) : Missing
    /** The customer hasn't given [name] for the product yet ("Message on the cake"); their answer is kept word for word. */
    data class Detail(val itemIndex: Int, val productCode: String, val name: String) : Missing
    /** The shop offers delivery and pickup and the customer hasn't said which (Phase C.4). */
    data object Fulfilment : Missing
    /** The items come to less than the shop's minimum order (Phase C.4); [itemCount] is where a new item goes. */
    data class BelowMinimum(val minimumMinor: Long, val subtotalMinor: Long, val itemCount: Int) : Missing
    data object Location : Missing
    /**
     * The shop only delivers to its own areas and the customer's address isn't in one.
     * [place] is the town we understood ("Kumasi, Ashanti"), or the customer's words.
     */
    data class NotServed(val place: String, val homeVisit: Boolean = false) : Missing
}

/**
 * Result of understanding one message ([ShopActions.understand]): the order so far (merged with the draft),
 * where to route it, and what is missing. Every action after understanding is triggered by this.
 */
data class TurnAnalysis(
    val intent: CustomerIntent,
    val route: Route,
    val missing: Missing? = null,
    val confidence: Double,
    val handOffReason: String? = null,
    /** The location pin behind [intent]'s delivery place, if the customer sent one. */
    val pin: Pin? = null,
    /** Custom details given so far for the order's products. */
    val details: List<ItemDetail> = emptyList(),
    /** The booking so far (a time the customer named that is free is filled in by [Router]). */
    val booking: Booking = Booking(),
    /** Collect instead of delivery (Phase C.4); null until known or when nothing needs delivering. */
    val pickup: Boolean? = null,
    /** Outside opening hours with the shop's away message on: reply with it and nothing else (Phase C.4). */
    val away: Boolean = false,
    /** Asked for a lower price and the shop's prices are fixed: say so, keep the order as it is (Phase C.8). */
    val haggle: Boolean = false,
)

/** Last object of every turn. Nothing is triggered by it, so the agent process stops after one reply. */
data class TurnHandled(val route: Route)
