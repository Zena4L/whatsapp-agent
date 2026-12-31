package com.orderassistant.intent

import com.embabel.agent.api.common.Ai
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.Thinking
import com.orderassistant.catalog.Catalog

/**
 * Turns one customer message into a [CustomerIntent] (P1.4).
 * Temperature 0; thinking left unset, which Embabel sends to Ollama as think=false.
 * The catalog is given without prices: the LLM never decides prices.
 */
class IntentExtractor(private val llm: LlmOptions) {

    /** By model name (the eval harness compares models). The app uses a role: `IntentExtractor(LlmOptions.withLlmForRole("cheapest"))`. */
    constructor(model: String) : this(LlmOptions.withModel(model))

    /**
     * @param conversationContext what the customer is in the middle of (order so far, the question we asked), if anything
     * @param thinkingBudget turn on model thinking with this token budget; only for a retry on an unclear message (P3.7)
     */
    fun extract(
        message: String,
        catalog: Catalog,
        ai: Ai,
        conversationContext: String? = null,
        thinkingBudget: Int? = null,
    ): CustomerIntent {
        var options = llm.withTemperature(0.0)
        if (thinkingBudget != null) options = options.withThinking(Thinking.withTokenBudget(thinkingBudget))
        return ai.withLlm(options).createObject(prompt(message, catalog, conversationContext), CustomerIntent::class.java)
    }

    companion object {
        fun prompt(message: String, catalog: Catalog, conversationContext: String? = null): String = """
            You read WhatsApp messages sent to a small shop in ${catalog.country} and extract what the customer wants.
            Customers mix ${catalog.languagesText()}, and voice notes are transcribed automatically,
            so expect misspellings of product and place names.

            Shop catalog (use these product ids and this spelling of the options, such as colours):
            ${catalog.promptText().replace("\n", "\n            ")}

            Delivery areas: ${catalog.deliveryAreas.joinToString(", ").ifEmpty { "-" }} (the customer may give any address in the country;
            copy the whole address as they wrote it, with landmarks)

            Rules:
            - intent: PLACE_ORDER only if the customer says they want to buy ("I want", "I'll take", "send me",
              "me pɛ", a quantity to buy). Asking about price, colours, sizes, stock or delivery without saying
              they want it is ASK_QUESTION, even if they name a product and colour.
              Adding to, removing from or changing an order they already placed is CHANGE_ORDER.
              Asking where their order is, when it will arrive, or whether payment was received is ORDER_STATUS.
            - Map each product the customer mentions to a catalog id. Use null only if nothing in the catalog fits.
            - options: the customer's choices other than size (colour, flavour, storage, style), in the catalog's spelling.
            - size: copy the customer's own words for the size or length (e.g. "large", "forty two", "12 inch"). Do not convert it.
            - One item per distinct set of choices. qty is the number of that exact item: "2 black sneakers" -> qty 2.
              If the customer gives a total and then a breakdown ("three pairs: one white, two red"), use the breakdown.
            - Voice transcripts mishear numbers that sound like words: "to" or "too" straight before a product or colour
              ("I want to black sneakers") means 2, and "for" straight before one means 4.
            - If a number is not said, qty is 1. Never invent a size or option that was not said: leave it out (size JSON
              null, not the text "null") and list it in unclear.
            - Do not work out prices or totals.
            - selfRatedConfidence: below 0.5 if the message is garbled or you had to guess.
            ${contextBlock(conversationContext)}

            Customer message:
            ""${'"'}
            $message
            ""${'"'}
        """.trimIndent()

        private fun contextBlock(conversationContext: String?): String =
            if (conversationContext.isNullOrBlank()) ""
            else ("\nConversation so far (the customer may be answering our question or changing this order;\n" +
                "return the complete, updated order, keeping what they did not change):\n" + conversationContext)
                .replace("\n", "\n            ")
    }
}
