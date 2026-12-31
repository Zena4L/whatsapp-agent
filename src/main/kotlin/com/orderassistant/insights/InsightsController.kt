package com.orderassistant.insights

import com.orderassistant.agent.ReplyComposer
import com.orderassistant.console.ConsolePage
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.domain.OrderStatus
import com.orderassistant.inbox.SellerReplies
import com.orderassistant.inbox.SendResult
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.orders.OrdersRepository
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopContext
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.Duration
import java.util.UUID

/**
 * Phase I.7: where sales were lost (sold out, not stocked, areas not served, hand-offs) and prices nobody confirmed,
 * with a one-tap follow-up inside WhatsApp's 24-hour window.
 */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/insights")
class InsightsController(
    private val insights: InsightsRepository,
    private val orders: OrdersRepository,
    private val service: OrderService,
    private val replies: SellerReplies,
    private val businesses: BusinessRepository,
    private val shops: com.orderassistant.shop.ShopRepository,
    @Value("\${app.insights.stale-cart-after:PT2H}") private val staleCartAfter: Duration,
) {

    @GetMapping
    fun page(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @RequestParam(required = false) period: String?,
        model: Model,
    ): String {
        val shop = seller.businessId
        val p = Period.of(period ?: Period.DAYS_30, null, null, insights.timeZone(shop))
        val view = InsightsPage.build(
            InsightsPage.Inputs(
                period = p,
                stock = insights.lostDemand(shop, p, "STOCK"),
                notSold = insights.lostDemand(shop, p, "PRODUCT"),
                areas = insights.lostDemand(shop, p, "NOT_SERVED"),
                handoffs = insights.handoffReasons(shop, p),
                carts = insights.staleCarts(shop, staleCartAfter),
                prices = insights.productPrices(shop),
                firstTurnAt = insights.firstTurnAt(shop),
                currency = currency(shop),
            ),
        )
        model.addAttribute("active", "insights")
        model.addAttribute("v", view)
        model.addAttribute("staleHours", staleCartAfter.toHours())
        return "console/insights"
    }

    /** Sends the customer their unconfirmed price again, with Confirm / Change buttons the bot handles. */
    @PostMapping("/carts/{orderId}/follow-up")
    fun followUp(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable orderId: UUID, flash: RedirectAttributes): String {
        val shop = seller.businessId
        val detail = orders.detail(shop, orderId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val order = service.view(shop, orderId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (order.status != OrderStatus.PENDING_CONFIRMATION) {
            flash.addFlashAttribute("error", "That price isn't waiting any more: the order is ${Overview.statusLabel(order.status.name).lowercase()}.")
            return BACK
        }
        val business = checkNotNull(businesses.findById(shop)) { "Seller's business is gone" }
        val nudge = ReplyComposer(ShopContext(business, null, null, emptyList(), emptyList()).withWording(shops.wording(shop))).followUp(order)
        val result = replies.followUp(shop, detail.customerId, seller.userId, nudge.content, nudge.buttons, orderId)
        when (result) {
            SendResult.Sent -> flash.addFlashAttribute("notice", "Reminder sent to ${detail.customer}. If they tap Confirm, the order shows under Confirmed.")
            SendResult.WindowClosed -> flash.addFlashAttribute("error", "${detail.customer} last wrote more than 24 hours ago, so WhatsApp won't let us message them first.")
            SendResult.NotConnected -> flash.addFlashAttribute("error", "Connect your WhatsApp number before sending reminders.")
            is SendResult.Failed -> flash.addFlashAttribute("error", result.reason)
            SendResult.NoCustomer -> throw ResponseStatusException(HttpStatus.NOT_FOUND)
            SendResult.Empty -> {}
        }
        return BACK
    }

    private fun currency(shop: UUID) = businesses.findById(shop)?.currency ?: "GHS"

    private companion object {
        const val BACK = "redirect:/console/insights#carts"
    }
}
