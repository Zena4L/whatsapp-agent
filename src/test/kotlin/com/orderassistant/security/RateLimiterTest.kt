package com.orderassistant.security

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class RateLimiterTest {
    private var now = Instant.parse("2027-01-01T10:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }
    private val limiter = RateLimiter(clock)

    @Test
    fun `allows the limit per window, per key, then resets`() {
        repeat(3) { assertTrue(limiter.tryAcquire("a", 3, Duration.ofMinutes(1))) }
        assertFalse(limiter.tryAcquire("a", 3, Duration.ofMinutes(1)))
        assertTrue(limiter.tryAcquire("b", 3, Duration.ofMinutes(1)), "another key has its own count")
        now = now.plusSeconds(61)
        assertTrue(limiter.tryAcquire("a", 3, Duration.ofMinutes(1)), "a new minute, a new count")
    }

    @Test
    fun `once allows one per window`() {
        assertTrue(limiter.once("busy", Duration.ofMinutes(1)))
        assertFalse(limiter.once("busy", Duration.ofMinutes(1)))
        now = now.plusSeconds(60)
        assertTrue(limiter.once("busy", Duration.ofMinutes(1)))
    }
}
