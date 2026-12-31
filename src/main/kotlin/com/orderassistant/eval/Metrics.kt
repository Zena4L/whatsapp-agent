package com.orderassistant.eval

import kotlin.math.ceil

object Metrics {
    /** Nearest-rank percentile; null for no data. */
    fun percentile(values: List<Long>, p: Double): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /** Confidence bands used by the P4.2 policy. */
    fun band(confidence: Double): String = when {
        confidence < 0.3 -> "<0.3"
        confidence < 0.6 -> "0.3-0.6"
        else -> ">=0.6"
    }

    val bands = listOf("<0.3", "0.3-0.6", ">=0.6")
}
