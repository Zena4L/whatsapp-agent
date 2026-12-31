package com.orderassistant.orders

import com.orderassistant.agent.ReplyComposer
import java.util.Locale
import java.time.format.DateTimeFormatter
import com.orderassistant.shop.PaymentResult
import com.orderassistant.insights.Overview
import com.orderassistant.console.ConsolePage
import com.orderassistant.console.MoneyView
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.domain.OrderStatus
import com.orderassistant.inbox.CustomerServiceWindow
import com.orderassistant.inbox.SellerReplies
import com.orderassistant.inbox.SendResult
import com.orderassistant.insights.InsightsRepository
import com.orderassistant.insights.Period
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.StatusChange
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
import java.util.UUID

/**
 * Phase I.5: the seller's orders. Changing an order goes through [OrderService] (which keeps stock and the order
 * history right); telling the customer uses [ReplyComposer] text and only inside WhatsApp's 24-hour window.
 */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/orders")
class OrdersController(
    private val orders: OrdersRepository,
    private val service: OrderService,
    private val replies: SellerReplies,
    private val insights: InsightsRepository,
    private val businesses: BusinessRepository,
    private val shops: com.orderassistant.shop.ShopRepository,
) {

    @GetMapping
    fun list(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @RequestParam(required = false) tab: String?,
        @RequestParam(required = false) period: String?,
        @RequestParam(required = false) region: String?,
        @RequestParam(required = false) bus: String?,
        @RequestParam(required = false) q: String?,
        model: Model,
    ): String {
        val shop = seller.businessId
        val zone = insights.timeZone(shop)
        val t = OrderTab.of(tab)
        val p = period?.takeIf { it in listOf(Period.TODAY, Period.DAYS_7, Period.DAYS_30) }?.let { Period.of(it, null, null, zone) }
        val byBus = when (bus) { "yes" -> true; "no" -> false; else -> null }
        val currency = currency(shop)
        val rows = orders.list(shop, OrderFilter(t, p?.start, p?.end, region?.ifBlank { null }, byBus, q))
        model.addAttribute("active", "orders")
        model.addAttribute("tab", t)
        model.addAttribute("tabs", OrderTab.entries)
        model.addAttribute("counts", orders.tabCounts(shop).mapKeys { it.key.key })
        model.addAttribute("rows", rows.map { OrdersView.row(it, currency, zone) })
        model.addAttribute("regions", orders.regions(shop))
        model.addAttribute("f", mapOf("period" to (period ?: ""), "region" to (region ?: ""), "bus" to (bus ?: ""), "q" to (q ?: "")))
        return "console/orders"
    }

    @GetMapping("/{orderId}")
    fun detail(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable orderId: UUID, model: Model): String {
        val shop = seller.businessId
        val d = orders.detail(shop, orderId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val zone = insights.timeZone(shop)
        val money = MoneyView(currency(shop))
        val (pay, tone) = OrdersView.payment(d.status, d.totalMinor, d.paidMinor)
        model.addAttribute("active", "orders")
        model.addAttribute("o", d)
        model.addAttribute("ref", OrdersView.ref(d.id))
        model.addAttribute("statusLabel", Overview.statusLabel(d.status))
        val view = service.view(shop, orderId)
        model.addAttribute("view", view)
        // Phase C.3: a service booking's time, in Ghana time.
        // Phase C.4: the seller's own rule, shown where they mark the order out for delivery.
        model.addAttribute("payFirst", !shops.rules(shop).payment.deliverBeforePaid && d.paidMinor < d.totalMinor && d.status != "CANCELLED")
        model.addAttribute("booking", view?.scheduledAt?.let { com.orderassistant.shop.Slots.range(it, view.scheduledEnd!!) })
        model.addAttribute("money", money)
        model.addAttribute("currency", currency(shop))
        model.addAttribute("placed", PLACED.format(d.createdAt.atZone(zone)))
        model.addAttribute("payment", pay)
        model.addAttribute("paymentTone", tone)
        model.addAttribute("left", money.format(maxOf(d.totalMinor - d.paidMinor, 0)))
        model.addAttribute("timeline", OrdersView.timeline(orders.events(shop, orderId), zone))
        model.addAttribute("payments", orders.payments(shop, orderId))
        model.addAttribute("methods", OrdersView.METHODS)
        model.addAttribute("windowOpen", CustomerServiceWindow.isOpen(d.lastInboundAt))
        model.addAttribute("canSend", d.status in OrderTab.CONFIRMED.statuses)
        model.addAttribute("canDeliver", d.status in OrderTab.CONFIRMED.statuses || d.status == "OUT_FOR_DELIVERY")
        model.addAttribute("canCancel", d.status != "DELIVERED" && d.status != "CANCELLED")
        model.addAttribute("canPay", d.status != "CANCELLED" && d.status != "PENDING_CONFIRMATION" && d.paidMinor < d.totalMinor)
        return "console/order"
    }

    @PostMapping("/{orderId}/out")
    fun out(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable orderId: UUID,
            @RequestParam(required = false) notify: Boolean?, flash: RedirectAttributes): String =
        change(seller, orderId, notify, null, "Marked out for delivery.", flash) {
            service.advance(seller.businessId, orderId, OrderStatus.OUT_FOR_DELIVERY, seller.userId)
        }

    @PostMapping("/{orderId}/delivered")
    fun delivered(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable orderId: UUID,
                  @RequestParam(required = false) notify: Boolean?, flash: RedirectAttributes): String =
        change(seller, orderId, notify, null, "Marked delivered. The stock is taken off your shelf.", flash) {
            service.advance(seller.businessId, orderId, OrderStatus.DELIVERED, seller.userId)
        }

    @PostMapping("/{orderId}/cancel")
    fun cancel(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable orderId: UUID,
               @RequestParam(required = false) reason: String?, @RequestParam(required = false) notify: Boolean?, flash: RedirectAttributes): String =
        change(seller, orderId, notify, reason, "Order cancelled. Any reserved stock is back on sale.", flash) {
            service.cancelBySeller(seller.businessId, orderId, reason, seller.userId)
        }

    @PostMapping("/{orderId}/payment")
    fun payment(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @PathVariable orderId: UUID,
        @RequestParam amount: String,
        @RequestParam method: String,
        @RequestParam(required = false) note: String?,
        @RequestParam(required = false) notify: Boolean?,
        flash: RedirectAttributes,
    ): String {
        val shop = seller.businessId
        val d = visible(shop, orderId)
        val minor = OrdersView.parseAmount(amount)
        if (minor == null) {
            flash.addFlashAttribute("error", "Enter the amount you received, like 450 or 450.50.")
            return back(orderId)
        }
        val money = MoneyView(currency(shop))
        // The status and the amount still owed are checked by the service under the order's row lock.
        when (val r = service.recordManualPayment(shop, orderId, minor, method.takeIf { it in OrdersView.METHODS } ?: "Other",
            note?.trim()?.ifEmpty { null }, seller.userId)) {
            PaymentResult.NotFound -> throw ResponseStatusException(HttpStatus.NOT_FOUND)
            is PaymentResult.NotAllowed -> flash.addFlashAttribute("error", "Payments can only be recorded for confirmed orders.")
            is PaymentResult.TooMuch -> flash.addFlashAttribute("error",
                if (r.owedMinor == 0L) "This order is already fully paid." else "That's more than the ${money.format(r.owedMinor)} still owed. Check the amount.")
            PaymentResult.Recorded -> {
                var notice = "Payment of ${money.format(minor)} recorded."
                if (notify == true) {
                    val view = service.view(shop, orderId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
                    notice += told(seller, d.customerId, orderId, composer(shop).paymentReceived(view, minor, d.paidMinor + minor).content)
                }
                flash.addFlashAttribute("notice", notice)
            }
        }
        return back(orderId)
    }

    // ---- helpers ----

    /** The order as the seller sees it; test-chat orders and other shops' orders are not found. */
    private fun visible(shop: UUID, orderId: UUID) = orders.detail(shop, orderId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    private fun change(seller: SellerPrincipal, orderId: UUID, notify: Boolean?, reason: String?, done: String, flash: RedirectAttributes,
                       action: () -> StatusChange): String {
        val d = visible(seller.businessId, orderId)
        when (val result = action()) {
            StatusChange.NotFound -> throw ResponseStatusException(HttpStatus.NOT_FOUND)
            is StatusChange.NotAllowed -> flash.addFlashAttribute("error", "This order is ${Overview.statusLabel(result.current.name).lowercase()}, so that can't be done.")
            is StatusChange.Done -> {
                var notice = done
                if (notify == true) notice += told(seller, d.customerId, orderId, composer(seller.businessId).sellerUpdate(result.order, reason).content)
                flash.addFlashAttribute("notice", notice)
            }
        }
        return back(orderId)
    }

    private fun told(seller: SellerPrincipal, customerId: UUID, orderId: UUID, text: String): String =
        when (val r = replies.notify(seller.businessId, customerId, seller.userId, text, orderId)) {
            SendResult.Sent -> " The customer was told on WhatsApp."
            SendResult.WindowClosed -> " The customer wasn't told: their last message was more than 24 hours ago."
            SendResult.NotConnected -> " The customer wasn't told: connect your WhatsApp number first."
            is SendResult.Failed -> " The customer wasn't told: ${r.reason}"
            else -> ""
        }

    private fun composer(shop: UUID): ReplyComposer {
        val business = checkNotNull(businesses.findById(shop)) { "Seller's business is gone" }
        return ReplyComposer(ShopContext(business, null, null, emptyList(), emptyList()).withWording(shops.wording(shop)))
    }

    private fun currency(shop: UUID) = businesses.findById(shop)?.currency ?: "GHS"

    private fun back(orderId: UUID) = "redirect:/console/orders/$orderId"

    private companion object {
        val PLACED: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.UK)
    }
}
