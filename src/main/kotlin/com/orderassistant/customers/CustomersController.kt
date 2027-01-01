package com.orderassistant.customers

import com.orderassistant.console.ConsolePage
import com.orderassistant.console.MoneyView
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.inbox.ChatView
import com.orderassistant.inbox.CustomerServiceWindow
import com.orderassistant.inbox.InboxRepository
import com.orderassistant.inbox.OrderCard
import com.orderassistant.insights.InsightsRepository
import com.orderassistant.insights.Overview
import com.orderassistant.messaging.BusinessRepository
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
import tools.jackson.databind.ObjectMapper
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Phase I.6: everyone who has messaged the shop, with the seller's own tags and notes. */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/customers")
class CustomersController(
    private val customers: CustomersRepository,
    private val inbox: InboxRepository,
    private val insights: InsightsRepository,
    private val businesses: BusinessRepository,
    private val mapper: ObjectMapper,
) {

    @GetMapping
    fun list(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @RequestParam(required = false) kind: String?,
        @RequestParam(required = false) contact: String?,
        @RequestParam(required = false) tag: String?,
        @RequestParam(required = false) q: String?,
        model: Model,
    ): String {
        val shop = seller.businessId
        val zone = insights.timeZone(shop)
        val filter = CustomerFilter(CustomerKind.of(kind), LastContact.of(contact), tag?.ifBlank { null }, q?.ifBlank { null })
        val rows = customers.list(shop, filter).map { CustomersView.row(it, currency(shop), zone) }
        model.addAttribute("active", "customers")
        model.addAttribute("rows", rows)
        model.addAttribute("kinds", CustomerKind.entries)
        model.addAttribute("contacts", LastContact.entries)
        model.addAttribute("tags", customers.shopTags(shop))
        model.addAttribute("f", mapOf("kind" to filter.kind.key, "contact" to filter.contact.key, "tag" to (tag ?: ""), "q" to (q ?: "")))
        model.addAttribute("filtered", filter != CustomerFilter())
        return "console/customers"
    }

    @GetMapping("/{customerId}")
    fun detail(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, model: Model): String {
        val shop = seller.businessId
        val c = inbox.customer(shop, customerId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val zone = insights.timeZone(shop)
        val money = MoneyView(currency(shop))
        val stats = customers.stats(shop, customerId)
        val chat = ChatView(zone, insights.productPrices(shop).mapValues { it.value.first }, mapper)
        val day = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
        val (badge, tone) = CustomersView.badge(c.openHandoff != null, c.pausedUntil, c.orders, c.firstSeen, java.time.Instant.now())
        model.addAttribute("active", "customers")
        model.addAttribute("c", c)
        model.addAttribute("initials", ChatView.initials(c.name))
        model.addAttribute("badge", badge)
        model.addAttribute("badgeTone", tone)
        model.addAttribute("stats", stats)
        model.addAttribute("firstSeen", CustomersView.date(c.firstSeen, zone))
        model.addAttribute("lastContact", stats.lastAt?.let { Overview.ago(it, java.time.Instant.now()) } ?: "never")
        model.addAttribute("spent", money.format(c.spentMinor))
        model.addAttribute("average", if (c.orders > 0) money.format(c.spentMinor / c.orders) else "—")
        model.addAttribute("lastOrder", CustomersView.date(stats.lastOrderAt, zone))
        model.addAttribute("windowOpen", CustomerServiceWindow.isOpen(c.lastInboundAt))
        model.addAttribute("tagsText", c.tags.joinToString(", "))
        model.addAttribute("shopTags", customers.shopTags(shop).filter { t -> c.tags.none { it.equals(t, ignoreCase = true) } })
        model.addAttribute("notes", CustomersView.notes(customers.notes(shop, customerId), zone))
        model.addAttribute("orders", inbox.orders(shop, customerId, limit = 20).map {
            OrderCard(it.id.toString(), it.status, Overview.statusLabel(it.status), money.format(it.totalMinor), day.format(it.createdAt.atZone(zone)), it.items)
        })
        model.addAttribute("history", CustomersView.history(
            inbox.messages(shop, customerId, limit = 100), customers.orderEvents(shop, customerId), customers.handoffs(shop, customerId), zone, chat::chip,
        ))
        return "console/customer"
    }

    @PostMapping("/{customerId}/tags")
    fun tags(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID,
             @RequestParam(required = false) tags: String?, flash: RedirectAttributes): String {
        val parsed = CustomersView.parseTags(tags)
        if (!customers.setTags(seller.businessId, customerId, parsed)) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        flash.addFlashAttribute("notice", if (parsed.isEmpty()) "Tags cleared." else "Tags saved.")
        return back(customerId)
    }

    /** Adds one suggested tag to the ones the customer has. */
    @PostMapping("/{customerId}/tags/add")
    fun addTag(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID,
               @RequestParam tag: String, flash: RedirectAttributes): String {
        val c = inbox.customer(seller.businessId, customerId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val merged = CustomersView.parseTags((c.tags + tag).joinToString(","))
        when {
            merged.size == c.tags.size -> flash.addFlashAttribute("notice", "That tag is already there.")
            // parseTags keeps the first MAX_TAGS, so a full list would drop the new tag without saying so.
            merged.none { it.equals(tag.trim(), ignoreCase = true) } ->
                flash.addFlashAttribute("error", "A customer can have up to ${CustomersView.MAX_TAGS} tags. Remove one first.")
            else -> {
                customers.setTags(seller.businessId, customerId, merged)
                flash.addFlashAttribute("notice", "Tag added.")
            }
        }
        return back(customerId)
    }

    @PostMapping("/{customerId}/notes")
    fun addNote(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID,
                @RequestParam(required = false) text: String?, flash: RedirectAttributes): String {
        val note = text?.trim().orEmpty()
        when {
            note.isEmpty() -> flash.addFlashAttribute("error", "Write the note first.")
            note.length > CustomersRepository.NOTE_MAX -> flash.addFlashAttribute("error", "Keep notes under ${CustomersRepository.NOTE_MAX} characters.")
            !customers.addNote(seller.businessId, customerId, seller.userId, note) -> throw ResponseStatusException(HttpStatus.NOT_FOUND)
            else -> flash.addFlashAttribute("notice", "Note saved.")
        }
        return back(customerId)
    }

    @PostMapping("/{customerId}/notes/{noteId}/delete")
    fun deleteNote(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, @PathVariable noteId: UUID,
                   flash: RedirectAttributes): String {
        if (!customers.deleteNote(seller.businessId, customerId, noteId)) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        flash.addFlashAttribute("notice", "Note deleted.")
        return back(customerId)
    }

    /** SEC.8: the customer asked the shop to delete their data. Orders and totals stay; see [CustomersRepository.erase]. */
    @PostMapping("/{customerId}/erase")
    fun erase(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable customerId: UUID, flash: RedirectAttributes): String {
        if (!customers.erase(seller.businessId, customerId)) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        log.info("Seller {} erased customer {} (business {})", seller.userId, customerId, seller.businessId)
        flash.addFlashAttribute("notice", "Customer erased. Their name, number, messages, notes and addresses are gone; order totals are kept.")
        return back(customerId)
    }

    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    private fun currency(shop: UUID) = businesses.findById(shop)?.currency ?: "GHS"

    private fun back(customerId: UUID) = "redirect:/console/customers/$customerId"
}
