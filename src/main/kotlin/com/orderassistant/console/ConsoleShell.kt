package com.orderassistant.console

import com.orderassistant.delivery.DeliveryCoverage
import com.orderassistant.insights.InsightsRepository
import com.orderassistant.whatsapp.WhatsAppAccountRepository
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Component
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ModelAttribute
import java.util.UUID

/** Marks a controller whose pages use the console layout (top bar, Shop and Setup navigation). */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class ConsolePage

/** Where the shop stands on the way to going live; drives the sidebar and the go-live checklist. */
data class SetupStatus(val connected: Boolean, val profileDone: Boolean, val products: Long, val zones: Long, val deliverySet: Boolean, val tested: Boolean, val live: Boolean) {
    val catalogDone: Boolean get() = products > 0 && deliverySet
    val canGoLive: Boolean get() = connected && catalogDone && tested
    val stepsDone: Int get() = listOf(connected, profileDone, catalogDone, tested).count { it }
}

@Component
@Profile("!eval")
class ConsoleShell(
    private val admin: ShopAdminRepository,
    private val accounts: WhatsAppAccountRepository,
    private val insights: InsightsRepository,
) {
    fun status(businessId: UUID, p: ShopProfile = admin.profile(businessId)) = SetupStatus(
        connected = accounts.find(businessId) != null,
        profileDone = !p.description.isNullOrBlank(),
        products = admin.productCount(businessId),
        zones = admin.zoneCount(businessId),
        deliverySet = p.delivery.coverage == DeliveryCoverage.NATIONWIDE || admin.zoneCount(businessId) > 0,
        tested = p.testOrderConfirmedAt != null,
        live = p.agentEnabled,
    )

    fun needsReply(businessId: UUID): Long = insights.needsReplyCount(businessId)
}

/** The shop name, setup status, unread count and plan notice every console page shows. */
@ControllerAdvice(annotations = [ConsolePage::class])
@Profile("!eval")
class ConsoleModelAdvice(
    private val admin: ShopAdminRepository, private val shell: ConsoleShell,
    private val billing: com.orderassistant.billing.BillingService,
) {

    @ModelAttribute
    fun common(@AuthenticationPrincipal seller: SellerPrincipal?, model: Model) {
        if (seller == null) return
        val profile = admin.profile(seller.businessId)
        model.addAttribute("seller", seller)
        model.addAttribute("shopName", profile.name)
        model.addAttribute("status", shell.status(seller.businessId, profile))
        model.addAttribute("needsReply", shell.needsReply(seller.businessId))
        // P9.5a: 80% / 100% of AI replies, the trial or plan ending soon, or stopped ([com.orderassistant.billing.BillingNotice] or null).
        model.addAttribute("billingNotice", billing.notice(seller.businessId))
    }
}
