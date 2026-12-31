package com.orderassistant.intent

import com.embabel.agent.api.common.Ai
import com.embabel.common.ai.model.LlmOptions
import com.orderassistant.catalog.Catalog

/**
 * Turns one customer message into a [CustomerIntent] (P1.4).
 * Temperature 0; thinking left unset, which Embabel sends to Ollama as think=false.
 * The catalog is given without prices: the LLM never decides prices.
 */
class IntentExtractor(private val model: String) {

    fun extract(message: String, catalog: Catalog, ai: Ai): CustomerIntent =
        ai.withLlm(LlmOptions.withModel(model).withTemperature(0.0))
            .createObject(prompt(message, catalog), CustomerIntent::class.java)

    companion object {
        fun prompt(message: String, catalog: Catalog): String = """
            You read WhatsApp messages sent to a small shop in Ghana and extract what the customer wants.
            Customers mix English, Twi and Ghanaian Pidgin, and voice notes are transcribed automatically,
            so expect misspellings of product and place names.

            Shop catalog (use these product ids and this spelling of colours and sizes):
            ${catalog.promptText().replace("\n", "\n            ")}

            Delivery areas: ${catalog.deliveryAreas.joinToString(", ")}

            Rules:
            - Map each product the customer mentions to a catalog id. Use null only if nothing in the catalog fits.
            - variant: use the catalog's spelling of the colour.
            - size: copy the customer's own words for the size (e.g. "large", "forty two", "12 inch"). Do not convert it.
            - One item per distinct colour and size. qty is the number of that exact item: "2 black sneakers" -> qty 2.
              If the customer gives a total and then a breakdown ("three pairs: one white, two red"), use the breakdown.
            - If a number is not said, qty is 1. Never invent a size or colour that was not said: use JSON null (not the
              text "null") and list it in unclear.
            - Do not work out prices or totals.
            - selfRatedConfidence: below 0.5 if the message is garbled or you had to guess.

            Customer message:
            ""${'"'}
            $message
            ""${'"'}
        """.trimIndent()
    }
}
