package com.orderassistant.intent

import com.orderassistant.catalog.Catalog
import com.orderassistant.catalog.Product

/**
 * Deterministic clean-up after extraction: maps what the customer said onto catalog spellings.
 * The LLM reports sizes as said ("large", "forty two"); code decides the catalog size ("L", "42").
 * Values that match nothing are kept as said, so the confidence score and clarifying questions can see them.
 */
class CatalogResolver {

    fun resolve(intent: CustomerIntent, catalog: Catalog): CustomerIntent = intent.copy(
        items = intent.items.map { resolveItem(it, catalog) },
        deliveryLocation = clean(intent.deliveryLocation)?.let { resolveArea(it, catalog) },
        deliveryTime = clean(intent.deliveryTime),
    )

    private fun resolveItem(item: RequestedItem, catalog: Catalog): RequestedItem {
        val productId = clean(item.productId)
        val product = catalog.product(productId)
        val variant = clean(item.variant)
        val size = clean(item.size)
        return item.copy(
            productId = productId,
            variant = when {
                product != null && variant != null -> resolveVariant(variant, product)
                product != null -> colourInWords(item.mention, product)   // "the blue one", "black sneakers"
                else -> variant
            },
            size = if (product != null && size != null) resolveSize(size, product) else size,
        )
    }

    internal fun resolveVariant(said: String, product: Product): String =
        product.variants.firstOrNull { it.equals(said.trim(), ignoreCase = true) } ?: said

    /** The one catalog colour named as a whole word in the customer's words for the item, if exactly one is. */
    internal fun colourInWords(words: String?, product: Product): String? {
        val text = words?.lowercase() ?: return null
        return product.variants.filter { Regex("\\b${Regex.escape(it.lowercase())}\\b").containsMatchIn(text) }.singleOrNull()
    }

    internal fun resolveSize(said: String, product: Product): String {
        val key = sizeKey(said)
        return product.sizes.firstOrNull { sizeKey(it) == key } ?: said
    }

    private fun resolveArea(said: String, catalog: Catalog): String =
        catalog.deliveryAreas.firstOrNull { it.equals(said.trim(), ignoreCase = true) } ?: said

    companion object {
        private val nulls = setOf("null", "none", "n/a", "na", "unknown", "not specified", "-", "")

        /** Small models sometimes return the string "null" instead of null. */
        fun clean(value: String?): String? = value?.trim()?.takeUnless { it.lowercase() in nulls }

        private val units = mapOf(
            "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
            "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13,
            "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
        )
        private val tens = mapOf(
            "twenty" to 20, "thirty" to 30, "forty" to 40, "fourty" to 40, "fifty" to 50, "sixty" to 60,
        )
        private val letterSizes = linkedMapOf(
            "double extra large" to "xxl", "extra extra large" to "xxl", "2xl" to "xxl", "xxl" to "xxl",
            "doublexl" to "xxl", "xxlarge" to "xxl", "xlarge" to "xl",
            "extra large" to "xl", "x large" to "xl", "xl" to "xl",
            "extra small" to "xs", "xs" to "xs",
            "small" to "s", "medium" to "m", "large" to "l",
        )

        /**
         * Normalised comparison key: "Size forty two" -> "42", "large" -> "l", "12 inches" -> "12inch", "2 XL" -> "xxl".
         * The one size normaliser: the eval scorer uses it too.
         */
        internal fun sizeKey(raw: String): String {
            var s = raw.lowercase().replace("\"", " inch ").replace(Regex("[^a-z0-9]+"), " ").trim()
            s = s.removePrefix("size ").removePrefix("number ").trim()
            s = wordsToNumbers(s)
            // "in" means inch only right after a number ("12 in"), not as an ordinary word
            s = s.replace(Regex("(\\d) ?(inches|inch|in)\\b"), "$1inch")
            letterSizes[s]?.let { return it }
            val compact = s.replace(" ", "")
            return letterSizes[compact] ?: compact
        }

        private fun wordsToNumbers(s: String): String {
            val words = s.split(" ")
            val out = mutableListOf<String>()
            var i = 0
            while (i < words.size) {
                val w = words[i]
                val t = tens[w]
                when {
                    t != null && i + 1 < words.size && (units[words[i + 1]] ?: 10) in 1..9 -> {
                        out += (t + units.getValue(words[i + 1])).toString(); i += 2
                    }
                    t != null -> { out += t.toString(); i++ }
                    units[w] != null -> { out += units.getValue(w).toString(); i++ }
                    else -> { out += w; i++ }
                }
            }
            return out.joinToString(" ")
        }
    }
}
