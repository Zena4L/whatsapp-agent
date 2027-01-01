package com.orderassistant.security

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent
import org.springframework.security.authentication.event.AuthenticationSuccessEvent
import org.springframework.security.web.authentication.WebAuthenticationDetails
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * SEC.8 (SEC.4's login throttling): after [MAX_PER_EMAIL] wrong passwords for one email, or [MAX_PER_IP] from one
 * address, within [WINDOW], logins for it are refused for [WINDOW]. The refusal looks like any failed login, so it
 * doesn't tell an attacker which emails exist. In memory, for one app instance.
 */
class LoginThrottle(private val clock: Clock = Clock.systemUTC()) {
    private val log = LoggerFactory.getLogger(javaClass)

    private class Failures(var since: Long, var count: Int, var lockedUntil: Long = 0)

    private val failures = ConcurrentHashMap<String, Failures>()

    fun isLocked(email: String?, ip: String?): Boolean {
        val now = clock.millis()
        return keys(email, ip).any { (failures[it]?.lockedUntil ?: 0) > now }
    }

    fun failed(email: String?, ip: String?) {
        val now = clock.millis()
        if (failures.size > 100_000) failures.entries.removeIf { now - it.value.since > WINDOW.toMillis() && it.value.lockedUntil < now }
        keys(email, ip).forEach { key ->
            val limit = if (key.startsWith("email:")) MAX_PER_EMAIL else MAX_PER_IP
            failures.compute(key) { _, f ->
                val current = if (f == null || now - f.since > WINDOW.toMillis()) Failures(now, 0) else f
                current.count++
                if (current.count >= limit && current.lockedUntil <= now) {
                    current.lockedUntil = now + WINDOW.toMillis()
                    log.warn("Login locked for 15 minutes after {} failures ({})", current.count, key.substringBefore(':'))
                }
                current
            }
        }
    }

    fun succeeded(email: String?) {
        email?.let { failures.remove("email:${it.trim().lowercase()}") }
    }

    @EventListener
    fun onFailure(event: AuthenticationFailureBadCredentialsEvent) =
        failed(event.authentication.name, (event.authentication.details as? WebAuthenticationDetails)?.remoteAddress)

    @EventListener
    fun onSuccess(event: AuthenticationSuccessEvent) = succeeded(event.authentication.name)

    /** Stops a login POST for a locked email or address before the password is checked. */
    fun filter(loginPath: String, failureUrl: String) = object : OncePerRequestFilter() {
        override fun shouldNotFilter(request: HttpServletRequest) =
            request.method != "POST" || request.requestURI.removePrefix(request.contextPath) != loginPath

        override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
            if (isLocked(request.getParameter("email"), request.remoteAddr)) {
                response.sendRedirect(request.contextPath + failureUrl)
                return
            }
            chain.doFilter(request, response)
        }
    }

    private fun keys(email: String?, ip: String?): List<String> = listOfNotNull(
        email?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { "email:$it" },
        ip?.takeIf { it.isNotEmpty() }?.let { "ip:$it" },
    )

    companion object {
        const val MAX_PER_EMAIL = 5
        /** Higher than per email: many people in Ghana share one mobile-network address. */
        const val MAX_PER_IP = 30
        val WINDOW: Duration = Duration.ofMinutes(15)
    }
}
