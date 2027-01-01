package com.orderassistant.security

import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * SEC.8 (SEC.3's rate limits): counts events per key in fixed windows, in memory. Enough for one app instance;
 * with several instances the limits are per instance (move the counts to Postgres then).
 */
class RateLimiter(private val clock: Clock = Clock.systemUTC()) {
    private class Window(val startMs: Long, var count: Int)

    private val windows = ConcurrentHashMap<String, Window>()

    /** Records one event for [key] and returns true if it is within [limit] events per [per]. */
    fun tryAcquire(key: String, limit: Int, per: Duration): Boolean {
        val now = clock.millis()
        if (windows.size > MAX_KEYS) windows.entries.removeIf { now - it.value.startMs > MAX_WINDOW_MS }
        var allowed = false
        windows.compute(key) { _, w ->
            val current = if (w == null || now - w.startMs >= per.toMillis()) Window(now, 0) else w
            if (current.count < limit) { current.count++; allowed = true }
            current
        }
        return allowed
    }

    /** Like [tryAcquire] with a limit of one: true at most once per [per] for [key] (e.g. one "busy" reply a minute). */
    fun once(key: String, per: Duration): Boolean = tryAcquire(key, 1, per)

    private companion object {
        const val MAX_KEYS = 50_000
        val MAX_WINDOW_MS = Duration.ofHours(2).toMillis()
    }
}
