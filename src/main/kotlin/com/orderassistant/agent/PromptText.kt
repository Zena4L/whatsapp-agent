package com.orderassistant.agent

/**
 * SEC.8: text from sellers and customers that goes into prompts. The model has an 8k context, so long text could
 * push the rules out of it; control characters could fake line structure. Limits apply when saving and again here.
 */
object PromptText {
    /** Shop description and policies. */
    const val SHOP_TEXT = 1000
    /** One product's description. */
    const val PRODUCT_DESCRIPTION = 300
    /** Shop, product and person names. */
    const val NAME = 100

    private val CONTROL = Regex("[\\p{Cc}&&[^\\n\\t]]|[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]")

    /** [text] without control or direction-override characters, cut to [max] characters. */
    fun clip(text: String, max: Int): String {
        val clean = text.replace(CONTROL, "")
        return if (clean.length <= max) clean else clean.take(max).trimEnd() + "…"
    }

    /** For saving seller input: trimmed, control characters removed, cut to [max]. */
    fun clean(text: String, max: Int): String = text.replace(CONTROL, "").trim().take(max)
}
