package com.orderassistant.security

import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import java.util.UUID

/** Anyone who acts for exactly one shop. Its [businessId] becomes the database tenant (Phase SEC, RLS). */
interface TenantPrincipal {
    val businessId: UUID
}

/** Per-action permissions, checked with @PreAuthorize. Only code grants them, never a request. */
object Authorities {
    const val SHOP_EDIT = "SHOP_EDIT"
    const val CATALOG_EDIT = "CATALOG_EDIT"
    const val SHOP_GO_LIVE = "SHOP_GO_LIVE"
    const val WHATSAPP_CONNECT = "WHATSAPP_CONNECT"
    const val TEST_CHAT = "TEST_CHAT"
    const val ORDER_PROPOSE = "ORDER_PROPOSE"
    const val ORDER_CONFIRM = "ORDER_CONFIRM"
    const val HANDOFF_CREATE = "HANDOFF_CREATE"
    /** Phase I: see insights, act on orders, edit customers' tags and notes, reply in a chat. */
    const val INSIGHTS_VIEW = "INSIGHTS_VIEW"
    const val ORDER_MANAGE = "ORDER_MANAGE"
    const val CUSTOMER_EDIT = "CUSTOMER_EDIT"
    const val CHAT_REPLY = "CHAT_REPLY"
    /** Phase 5: only the payment provider's signed webhook gets this. Nobody has it yet. */
    const val ORDER_MARK_PAID = "ORDER_MARK_PAID"
    /** P9.5a: see the shop's plan, claim a payment, switch voice notes and photos. */
    const val BILLING_MANAGE = "BILLING_MANAGE"
    /** P9.5a: the platform operator (emails in APP_OPERATOR_EMAILS): confirms or rejects sellers' payments. */
    const val OPERATOR = "OPERATOR"

    val SELLER = listOf(
        "ROLE_SELLER", SHOP_EDIT, CATALOG_EDIT, SHOP_GO_LIVE, WHATSAPP_CONNECT, TEST_CHAT,
        INSIGHTS_VIEW, ORDER_MANAGE, CUSTOMER_EDIT, CHAT_REPLY, BILLING_MANAGE,
    ).map(::SimpleGrantedAuthority)
    val AGENT = listOf("ROLE_AGENT", ORDER_PROPOSE, ORDER_CONFIRM, HANDOFF_CREATE).map(::SimpleGrantedAuthority)
    val SYSTEM = listOf("ROLE_SYSTEM").map(::SimpleGrantedAuthority)
}

/**
 * The identity an agent turn runs as: one shop, and only what an assistant may do there (propose and confirm
 * orders, hand off). It can't edit the catalog, go live, touch tokens or mark orders paid.
 */
data class AgentPrincipal(override val businessId: UUID) : TenantPrincipal

/** Internal work for one shop with no permissions beyond reading and writing its rows (dev seed). */
data class SystemPrincipal(override val businessId: UUID) : TenantPrincipal

private class TenantAuthentication(private val principal: TenantPrincipal, authorities: Collection<GrantedAuthority>) :
    AbstractAuthenticationToken(authorities) {
    init { isAuthenticated = true }
    override fun getCredentials(): Any? = null
    override fun getPrincipal(): Any = principal
}

object TenantContext {

    /** The shop of whoever is acting on this thread, or null. */
    fun businessId(): UUID? = (SecurityContextHolder.getContext().authentication?.principal as? TenantPrincipal)?.businessId

    fun requireBusinessId(): UUID = businessId() ?: throw IllegalStateException("No shop in the security context")

    /** Runs [block] as an agent of [businessId]; the previous identity is restored afterwards. */
    fun <T> asAgent(businessId: UUID, block: () -> T): T =
        runAs(TenantAuthentication(AgentPrincipal(businessId), Authorities.AGENT), block)

    /** Runs [block] as internal work for [businessId] (no action permissions). */
    fun <T> asSystem(businessId: UUID, block: () -> T): T =
        runAs(TenantAuthentication(SystemPrincipal(businessId), Authorities.SYSTEM), block)

    private fun <T> runAs(auth: Authentication, block: () -> T): T {
        val previous = SecurityContextHolder.getContext()
        val context = SecurityContextHolder.createEmptyContext().apply { authentication = auth }
        SecurityContextHolder.setContext(context)
        try {
            return block()
        } finally {
            SecurityContextHolder.setContext(previous)
        }
    }
}

/** For @PreAuthorize: `@tenant.owns(#businessId)`. */
@Component("tenant")
class TenantGuard {
    fun owns(businessId: UUID?): Boolean = businessId != null && businessId == TenantContext.businessId()
}
