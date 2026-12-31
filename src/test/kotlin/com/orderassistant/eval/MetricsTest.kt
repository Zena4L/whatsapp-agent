package com.orderassistant.eval

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MetricsTest {
    @Test
    fun `percentiles use nearest rank`() {
        val xs = (1..100).map { it.toLong() }
        assertEquals(50, Metrics.percentile(xs, 50.0))
        assertEquals(95, Metrics.percentile(xs, 95.0))
        assertEquals(7, Metrics.percentile(listOf(7L), 95.0))
        assertEquals(null, Metrics.percentile(emptyList(), 50.0))
    }

    @Test
    fun `confidence bands`() {
        assertEquals("<0.3", Metrics.band(0.1))
        assertEquals("0.3-0.6", Metrics.band(0.3))
        assertEquals(">=0.6", Metrics.band(0.6))
    }
}
