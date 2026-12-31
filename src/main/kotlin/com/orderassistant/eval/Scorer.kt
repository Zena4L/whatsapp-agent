package com.orderassistant.eval

import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem

/** Result of comparing one extracted intent with the expected one. */
data class SampleScore(
    val intentCorrect: Boolean,
    /** Order-level: intent right, and for orders/changes every item (product, variant, size, qty) right with none extra. */
    val orderCorrect: Boolean,
    val fields: Map<String, FieldCount>,
)

data class FieldCount(val correct: Int, val total: Int) {
    operator fun plus(o: FieldCount) = FieldCount(correct + o.correct, total + o.total)
}

/**
 * Scores extractions (P1.6). Order-level key fields: intent + items (product, variant, size, qty).
 * Delivery location is scored per field but not part of order-level correctness; delivery time is not scored
 * (free text such as "tomorrow afternoon" needs a date resolver first).
 */
object Scorer {

    fun score(expected: Expected, actual: CustomerIntent?): SampleScore {
        if (actual == null) {
            return SampleScore(false, false, fieldTotals(expected).mapValues { FieldCount(0, it.value) })
        }
        val intentOk = expected.intent == actual.intent
        val fields = mutableMapOf("intent" to FieldCount(if (intentOk) 1 else 0, 1))

        val itemsMatter = expected.intent == IntentType.PLACE_ORDER || expected.intent == IntentType.CHANGE_ORDER
        var itemsOk = true
        if (itemsMatter) {
            val pairs = match(expected.items, actual.items)
            var product = 0; var variant = 0; var size = 0; var qty = 0
            for ((exp, act) in pairs) {
                if (act == null) { itemsOk = false; continue }
                product++
                val v = norm(exp.variant) == norm(act.variant)
                val s = normSize(exp.size) == normSize(act.size)
                val q = exp.qty == act.qty
                if (v) variant++
                if (s) size++
                if (q) qty++
                if (!(v && s && q)) itemsOk = false
            }
            val extra = actual.items.size - pairs.count { it.second != null }
            if (extra > 0) itemsOk = false
            val n = expected.items.size
            // Extra items count against product precision: total grows by the number of extras.
            fields["item.product"] = FieldCount(product, n + extra)
            fields["item.variant"] = FieldCount(variant, n)
            fields["item.size"] = FieldCount(size, n)
            fields["item.qty"] = FieldCount(qty, n)
        }

        val expLoc = expected.delivery.location
        if (expLoc != null || actual.deliveryLocation != null) {
            fields["delivery.location"] = FieldCount(if (locationMatches(expLoc, actual.deliveryLocation)) 1 else 0, 1)
        }
        return SampleScore(intentOk, intentOk && itemsOk, fields)
    }

    /** Pairs each expected item with the best unused actual item: same product, then most matching fields. */
    internal fun match(expected: List<ExpectedItem>, actual: List<RequestedItem>): List<Pair<ExpectedItem, RequestedItem?>> {
        val unused = actual.toMutableList()
        return expected.map { exp ->
            val best = unused.filter { it.productId == exp.productId }
                .maxByOrNull { act ->
                    listOf(norm(exp.variant) == norm(act.variant), normSize(exp.size) == normSize(act.size), exp.qty == act.qty)
                        .count { it }
                }
            if (best != null) unused.remove(best)
            exp to best
        }
    }

    private fun fieldTotals(expected: Expected): Map<String, Int> = buildMap {
        put("intent", 1)
        if (expected.intent == IntentType.PLACE_ORDER || expected.intent == IntentType.CHANGE_ORDER) {
            val n = expected.items.size
            put("item.product", n); put("item.variant", n); put("item.size", n); put("item.qty", n)
        }
        if (expected.delivery.location != null) put("delivery.location", 1)
    }

    internal fun norm(s: String?): String? = s?.lowercase()?.replace(Regex("[^a-z0-9]+"), " ")?.trim()?.ifEmpty { null }

    private val sizeWords = mapOf(
        "small" to "s", "medium" to "m", "large" to "l", "extra large" to "xl", "x large" to "xl",
        "extra extra large" to "xxl", "2xl" to "xxl",
    )

    internal fun normSize(s: String?): String? {
        val n = norm(s)?.removePrefix("size ")?.trim() ?: return null
        val compact = n.replace(Regex("\\s*(inch|inches|in)$"), " inch").trim()
        return sizeWords[compact] ?: compact
    }

    internal fun locationMatches(expected: String?, actual: String?): Boolean {
        val e = norm(expected); val a = norm(actual)
        if (e == null || a == null) return e == a
        return a == e || a.contains(e) || e.contains(a)
    }
}
