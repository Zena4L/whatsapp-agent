package com.orderassistant.inbox

import com.orderassistant.console.ConsolePage
import com.orderassistant.console.MoneyView
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.insights.InsightsRepository
import com.orderassistant.insights.Overview
import com.orderassistant.messaging.BusinessRepository
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import org.springframework.web.server.ResponseStatusException
import org.springframework.http.HttpStatus
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.UUID

/**
 * Phase I.4: every WhatsApp chat with the shop. The seller can take a chat over (the bot goes quiet for that
 * customer), reply inside the 24-hour window, hand it back and close hand-offs.
 */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/conversations")
class ConversationsController(
    private val inbox: InboxRepository,
    private val replies: SellerReplies,
    private val insights: InsightsRepository,
    private val businesses: BusinessRepository,
    private val mapper: ObjectMapper,
) {

    @GetMapping
    fun list(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @RequestParam(defaultValue = InboxRepository.ALL) filter: String,
        @RequestParam(required = false) q: String?,
        model: Model,
    ): String {
        inboxModel(seller, filter, q, null, model)
        return "console/conversations"
    }

    @GetMapping("/{customerId}")
    fun chat(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @PathVariable customerId: UUID,
        @RequestParam(defaultValue = InboxRepository.ALL) filter: String,
        @RequestParam(required = false) q: String?,
        model: Model,
    ): String {
        inboxModel(seller, filter, q, customerId, model)
        chatModel(seller, customerId, model)
        return "console/conversations"
    }

    /** The messages alone, polled by htmx while the chat is open. */
    @GetMapping("/{customerId}/log")
    fun log(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, model: Model): String {
        chatModel(seller, customerId, model)
        return "console/conversations :: log"
    }

    @PostMapping("/{customerId}/takeover")
    fun takeOver(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, flash: RedirectAttributes): String {
        found(inbox.pause(seller.businessId, customerId, Instant.now().plus(InboxRepository.TAKEOVER)))
        flash.addFlashAttribute("notice", "You're handling this chat. The bot stays quiet for this customer for 24 hours, or until you hand it back.")
        return back(customerId)
    }

    @PostMapping("/{customerId}/handback")
    fun handBack(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, flash: RedirectAttributes): String {
        found(inbox.resume(seller.businessId, customerId))
        inbox.resolveHandoffs(seller.businessId, customerId)
        flash.addFlashAttribute("notice", "The bot is answering this customer again.")
        return back(customerId)
    }

    @PostMapping("/{customerId}/resolve")
    fun resolve(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, flash: RedirectAttributes): String {
        val closed = inbox.resolveHandoffs(seller.businessId, customerId)
        flash.addFlashAttribute("notice", if (closed > 0) "Marked as resolved." else "Nothing was waiting for you here.")
        return back(customerId)
    }

    @PostMapping("/{customerId}/reply")
    fun reply(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @PathVariable customerId: UUID,
        @RequestParam text: String,
        flash: RedirectAttributes,
    ): String {
        when (val r = replies.send(seller.businessId, customerId, seller.userId, text)) {
            SendResult.Sent -> {}
            SendResult.Empty -> flash.addFlashAttribute("error", "Write a message first.")
            SendResult.WindowClosed -> flash.addFlashAttribute("error", "This customer last wrote more than 24 hours ago. WhatsApp only lets you write first with an approved template, so wait for them to message again.")
            SendResult.NotConnected -> flash.addFlashAttribute("error", "Connect your WhatsApp number before replying.")
            SendResult.NoCustomer -> throw ResponseStatusException(HttpStatus.NOT_FOUND)
            is SendResult.Failed -> flash.addFlashAttribute("error", r.reason)
        }
        return back(customerId)
    }

    // ---- helpers ----

    private fun inboxModel(seller: SellerPrincipal, filter: String, q: String?, selected: UUID?, model: Model) {
        val f = filter.takeIf { it in listOf(InboxRepository.NEEDS, InboxRepository.BOT, InboxRepository.ALL) } ?: InboxRepository.ALL
        val view = view(seller.businessId)
        model.addAttribute("active", "conversations")
        model.addAttribute("filter", f)
        model.addAttribute("q", q ?: "")
        model.addAttribute("rows", view.rows(inbox.chats(seller.businessId, f, q), selected))
        model.addAttribute("selected", selected?.toString())
    }

    private fun chatModel(seller: SellerPrincipal, customerId: UUID, model: Model) {
        val shop = seller.businessId
        val customer = inbox.customer(shop, customerId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val currency = businesses.findById(shop)?.currency ?: "GHS"
        model.addAttribute("customer", customer)
        model.addAttribute("bubbles", view(shop).bubbles(inbox.messages(shop, customerId)))
        val money = MoneyView(currency)
        val day = java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.UK)
        val zone = insights.timeZone(shop)
        model.addAttribute("orders", inbox.orders(shop, customerId).map {
            OrderCard(it.id.toString(), it.status, Overview.statusLabel(it.status), money.format(it.totalMinor), day.format(it.createdAt.atZone(zone)), it.items)
        })
        model.addAttribute("spent", money.format(customer.spentMinor))
        model.addAttribute("initials", ChatView.initials(customer.name))
        model.addAttribute("since", java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.UK).format(customer.firstSeen.atZone(zone)))
        model.addAttribute("windowLeft", CustomerServiceWindow.timeLeft(customer.lastInboundAt))
        model.addAttribute("pausedUntil", customer.pausedUntil?.takeIf { customer.paused }?.let {
            java.time.format.DateTimeFormatter.ofPattern("EEE HH:mm", java.util.Locale.UK).format(it.atZone(insights.timeZone(shop)))
        })
    }

    private fun view(shop: UUID) = ChatView(insights.timeZone(shop), insights.productPrices(shop).mapValues { it.value.first }, mapper)

    private fun found(changed: Boolean) { if (!changed) throw ResponseStatusException(HttpStatus.NOT_FOUND) }

    private fun back(customerId: UUID) = "redirect:/console/conversations/$customerId"
}
