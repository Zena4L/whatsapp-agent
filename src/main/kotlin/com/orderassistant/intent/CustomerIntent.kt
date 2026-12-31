package com.orderassistant.intent

import com.fasterxml.jackson.annotation.JsonPropertyDescription

enum class IntentType {
    /** Wants to buy something. */
    PLACE_ORDER,

    /** Asks about a product, price, availability or delivery, without ordering yet. */
    ASK_QUESTION,

    /** Changes an order they already placed (add, remove, swap an option such as colour or size). */
    CHANGE_ORDER,

    /** Asks where their order is, or whether payment was received. */
    ORDER_STATUS,

    /** Anything else (greetings, off-topic). */
    OTHER,
}

/**
 * One item the customer mentioned. Kept flat: small local models struggle with deep nesting. The model reports what
 * was said ([options], [size]); code decides which of the product's options each value belongs to (Phase C.1).
 */
data class RequestedItem(
    @field:JsonPropertyDescription("Catalog product id, e.g. SNK-AIR. null if it matches no catalog product")
    val productId: String? = null,
    @field:JsonPropertyDescription("The customer's own words for the product")
    val mention: String = "",
    @field:JsonPropertyDescription("The customer's choices for this item other than size (colour, flavour, storage, style...), using the catalog's spelling. Empty if none said")
    val options: List<String> = emptyList(),
    @field:JsonPropertyDescription("Size or length exactly as the customer said it, e.g. large, forty two, 12 inch. null if not said")
    val size: String? = null,
    @field:JsonPropertyDescription("How many of this exact item (these choices and size). 1 if the customer did not say a number")
    val qty: Int = 1,
)

/**
 * Structured understanding of one customer message (text or transcribed voice note).
 * Every field has a default, so a model that leaves one out degrades to "ask about it" instead of failing.
 */
data class CustomerIntent(
    val intent: IntentType,
    val items: List<RequestedItem> = emptyList(),
    @field:JsonPropertyDescription("Delivery address or place as the customer wrote it, e.g. Madina, or Adum, near Kejetia market, Kumasi. null if not said")
    val deliveryLocation: String? = null,
    @field:JsonPropertyDescription("Delivery day/time as said, e.g. Saturday afternoon. null if not said")
    val deliveryTime: String? = null,
    @field:JsonPropertyDescription("Fields that are unclear or missing and should be asked about, e.g. size of Leather sandals")
    val unclear: List<String> = emptyList(),
    @field:JsonPropertyDescription("How sure you are that this is exactly what the customer meant, 0.0 to 1.0")
    val selfRatedConfidence: Double = 0.5,
)

/** Everything the customer chose for this item: the option values and the size, as one list for matching. */
val RequestedItem.said: List<String> get() = options + listOfNotNull(size)
