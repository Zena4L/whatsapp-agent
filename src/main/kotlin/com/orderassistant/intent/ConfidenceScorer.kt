package com.orderassistant.intent

import com.orderassistant.catalog.Catalog

/**
 * Confidence score for an extracted intent (P1.4a). Speech models return no confidence,
 * so this combines the extractor's self-rating with checks against the catalog.
 * The 0.3 / 0.6 bands (P4.2) get tuned from the eval's calibration table (P1.6).
 */
class ConfidenceScorer {

    fun score(intent: CustomerIntent, catalog: Catalog): Double {
        var score = intent.selfRatedConfidence.coerceIn(0.0, 1.0)
        val orderLike = intent.intent == IntentType.PLACE_ORDER || intent.intent == IntentType.CHANGE_ORDER

        if (intent.intent == IntentType.PLACE_ORDER && intent.items.isEmpty()) score *= 0.4

        if (orderLike) {
            for (item in intent.items) {
                val product = catalog.product(item.productId)
                if (product == null) {
                    score *= UNKNOWN_PRODUCT
                    continue
                }
                // Values are already in catalog spelling (CatalogResolver), so a plain comparison finds the off-catalog ones.
                val values = product.allOptions.flatMap { it.values }
                val offCatalog = item.said.count { said -> values.none { it.equals(said, ignoreCase = true) } }
                repeat(offCatalog) { score *= OFF_CATALOG_OPTION }
                if (intent.intent == IntentType.PLACE_ORDER) {
                    val unanswered = product.allOptions.count { option ->
                        option.values.size > 1 && item.said.none { s -> option.values.any { it.equals(s, ignoreCase = true) } }
                    }
                    // An off-catalog value was an answer to one of the options ("size 47"), already marked down above.
                    repeat((unanswered - offCatalog).coerceAtLeast(0)) { score *= MISSING_REQUIRED }
                }
                if (item.qty !in 1..MAX_REASONABLE_QTY) score *= OFF_CATALOG_OPTION
            }
        }
        return score.coerceIn(0.0, 1.0)
    }

    companion object {
        const val UNKNOWN_PRODUCT = 0.5
        const val OFF_CATALOG_OPTION = 0.7
        const val MISSING_REQUIRED = 0.85
        const val MAX_REASONABLE_QTY = 50
    }
}
