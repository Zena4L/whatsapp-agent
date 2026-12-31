package com.orderassistant.agent

import com.orderassistant.delivery.Pin
import com.orderassistant.domain.Business
import com.orderassistant.domain.Customer
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.shop.ShopContext
import com.orderassistant.whatsapp.NormalizedMessage
import java.util.UUID

/** Which order field a clarifying question asked about. */
enum class Field { PRODUCT, COLOUR, SIZE, LOCATION }

/**
 * The clarifying question we asked last: which field of which draft item ([itemIndex] is unused for LOCATION),
 * and how many times in a row we've asked it (so we never loop on one question, see [ShopBrain]).
 */
data class Asked(val field: Field, val itemIndex: Int = 0, val times: Int = 1) {
    fun sameQuestion(other: Asked?) = other != null && other.field == field && other.itemIndex == itemIndex
}

/**
 * Per-conversation state kept between messages (table conversation_state): the order being put together,
 * and the location pin the customer sent for it, if any.
 */
data class ConversationState(val draft: CustomerIntent? = null, val asked: Asked? = null, val pin: Pin? = null)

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
    /** The product the customer is replying about ("this one", P3.5), if any. */
    val referredProductCode: String? = null,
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

/** A tap on a row of one of our clarifying lists: fills [field] of draft item [itemIndex] with [value]. */
data class ListPick(val field: Field, val itemIndex: Int, val value: String) {
    companion object {
        fun id(field: Field, itemIndex: Int, value: String) = "pick:${field.name}:$itemIndex:$value"

        fun parse(replyId: String?): ListPick? {
            val parts = replyId?.split(":", limit = 4)?.takeIf { it.size == 4 && it[0] == "pick" } ?: return null
            val field = Field.entries.firstOrNull { it.name == parts[1] } ?: return null
            val index = parts[2].toIntOrNull() ?: return null
            return ListPick(field, index, parts[3])
        }
    }
}

enum class Route { PROPOSE_ORDER, CLARIFY, ANSWER_QUESTION, ORDER_STATUS, HAND_OFF, GREET, CONFIRM_ORDER, CHANGE_ORDER }

/** What is missing before an order can be proposed; [ShopActions.clarify] asks about exactly this one thing. */
sealed interface Missing {
    /** The message could not be understood well enough to act on. */
    data object Unclear : Missing
    data class Product(val itemIndex: Int, val mention: String?) : Missing
    data class Colour(val itemIndex: Int, val productCode: String) : Missing
    data class Size(val itemIndex: Int, val productCode: String) : Missing
    /** The chosen colour/size is sold out or has fewer than asked; offer what is in stock. */
    data class Stock(val itemIndex: Int, val productCode: String, val colour: String?, val size: String?, val available: Int) : Missing
    data object Location : Missing
    /**
     * The shop only delivers to its own areas and the customer's address isn't in one.
     * [place] is the town we understood ("Kumasi, Ashanti"), or the customer's words.
     */
    data class NotServed(val place: String) : Missing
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
)

/** Last object of every turn. Nothing is triggered by it, so the agent process stops after one reply. */
data class TurnHandled(val route: Route)
