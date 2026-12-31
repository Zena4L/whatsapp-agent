package com.orderassistant.console

import com.orderassistant.agent.ReplyComposer
import com.orderassistant.listening.VoiceProblem
import com.orderassistant.listening.VoiceNotes
import com.orderassistant.delivery.DeliveryCoverage
import com.orderassistant.delivery.DeliveryRules
import com.orderassistant.domain.Business
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.shop.Money
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopRepository
import com.orderassistant.whatsapp.PhoneNumberTakenException
import com.orderassistant.whatsapp.WhatsAppAccountRepository
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.util.UUID

/**
 * Phase S seller console: connect WhatsApp, shop profile, products and delivery, test chat and go live.
 * Server-rendered (Thymeleaf) with htmx for the live bits. Every read and write uses the signed-in seller's
 * business id, never one taken from the request.
 */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console")
class ConsoleController(
    private val businesses: BusinessRepository,
    private val shops: ShopRepository,
    private val admin: ShopAdminRepository,
    private val accounts: WhatsAppAccountRepository,
    private val cipher: TokenCipher,
    private val testChat: TestChatService,
    private val props: ConsoleProperties,
    private val shell: ConsoleShell,
    private val voice: VoiceNotes,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @GetMapping
    fun home(@AuthenticationPrincipal seller: SellerPrincipal): String {
        val s = shell.status(seller.businessId)
        return when {
            s.live -> "redirect:/console/overview"
            !s.connected && admin.profile(seller.businessId).connectRequestedAt == null -> "redirect:/console/connect"
            !s.profileDone -> "redirect:/console/profile"
            !s.catalogDone -> "redirect:/console/catalog"
            else -> "redirect:/console/test"
        }
    }

    // ---- Connect WhatsApp (S.4) ----

    @GetMapping("/connect")
    fun connect(@AuthenticationPrincipal seller: SellerPrincipal, model: Model): String {
        model.addAttribute("active", "connect")
        model.addAttribute("account", accounts.find(seller.businessId))
        model.addAttribute("profile", admin.profile(seller.businessId))
        model.addAttribute("embeddedSignupReady", props.metaAppId.isNotBlank())
        model.addAttribute("manualConnect", props.manualConnectEnabled)
        return "console/connect"
    }

    @PostMapping("/connect/request")
    fun requestConnect(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes): String {
        admin.requestConnect(seller.businessId)
        log.info("Seller {} asked for help connecting WhatsApp (business {})", seller.userId, seller.businessId)
        flash.addFlashAttribute("notice", "Thanks! We'll contact you to connect your number. Meanwhile, set up your shop.")
        return "redirect:/console/connect"
    }

    @PostMapping("/connect/manual")
    fun connectManual(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam phoneNumberId: String, @RequestParam(defaultValue = "") displayPhone: String, @RequestParam(defaultValue = "") accessToken: String,
    ): String {
        if (!props.manualConnectEnabled) return "redirect:/console/connect"
        val id = phoneNumberId.trim()
        if (!id.matches(Regex("[0-9]{5,30}"))) {
            flash.addFlashAttribute("error", "The phone number id is the long number on Meta's API Setup page (digits only).")
            return "redirect:/console/connect"
        }
        val token = accessToken.trim()
        if (token.isNotEmpty() && !cipher.configured) {
            flash.addFlashAttribute("error", "This server has no APP_ENCRYPTION_KEY, so it can't store a token. Leave the token empty to use the server's own.")
            return "redirect:/console/connect"
        }
        try {
            accounts.connect(seller.businessId, id, displayPhone.trim().ifEmpty { null }, token.ifEmpty { null }?.let(cipher::encrypt), "MANUAL")
        } catch (e: PhoneNumberTakenException) {
            flash.addFlashAttribute("error", "That number is already connected to another shop.")
            return "redirect:/console/connect"
        }
        flash.addFlashAttribute("notice", "WhatsApp number connected.")
        return "redirect:/console/connect"
    }

    // ---- Shop profile ----

    @GetMapping("/profile")
    fun profile(@AuthenticationPrincipal seller: SellerPrincipal, model: Model): String {
        val p = admin.profile(seller.businessId)
        model.addAttribute("active", "profile")
        model.addAttribute(
            "form",
            ProfileForm(p.name, p.description.orEmpty(), p.policies.orEmpty(), p.country, p.languages.joinToString(", "), p.handoffPhone.orEmpty()),
        )
        model.addAttribute("greeting", greeting(business(seller), p.name))
        summaryModel(seller, model)
        return "console/profile"
    }

    /** Phase I.9: the daily summary switch. */
    @PostMapping("/profile/summary")
    fun saveSummary(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam(required = false) enabled: Boolean?,
                    @RequestParam(defaultValue = "20") hour: Int, flash: RedirectAttributes): String {
        admin.updateSummary(seller.businessId, enabled == true, hour.coerceIn(0, 23))
        flash.addFlashAttribute("notice", if (enabled == true) "Daily summary on, at ${"%02d".format(hour.coerceIn(0, 23))}:00." else "Daily summary off.")
        return "redirect:/console/profile"
    }

    private fun summaryModel(seller: SellerPrincipal, model: Model) {
        val (on, hour) = admin.summary(seller.businessId)
        model.addAttribute("summaryOn", on)
        model.addAttribute("summaryHour", hour)
        model.addAttribute("hours", (6..23).toList())
        model.addAttribute("hasPhone", !admin.profile(seller.businessId).handoffPhone.isNullOrBlank())
    }

    @PostMapping("/profile")
    fun saveProfile(@AuthenticationPrincipal seller: SellerPrincipal, @ModelAttribute("form") form: ProfileForm, model: Model, flash: RedirectAttributes): String {
        if (form.name.isBlank()) {
            model.addAttribute("active", "profile")
            model.addAttribute("error", "Your shop needs a name.")
            model.addAttribute("greeting", greeting(business(seller), form.name))
            summaryModel(seller, model)
            return "console/profile"
        }
        admin.updateProfile(seller.businessId, form)
        flash.addFlashAttribute("notice", "Shop profile saved.")
        return "redirect:/console/profile"
    }

    /** htmx: the greeting customers get, as the seller types the shop name. Written by [ReplyComposer], like the real one. */
    @PostMapping("/profile/preview")
    fun preview(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam(defaultValue = "") name: String, model: Model): String {
        model.addAttribute("greeting", greeting(business(seller), name))
        return "console/fragments :: greeting"
    }

    // ---- Products and delivery ----

    @GetMapping("/catalog")
    fun catalog(@AuthenticationPrincipal seller: SellerPrincipal, model: Model, @RequestParam(required = false) edit: UUID?): String {
        val shop = shops.load(business(seller))
        model.addAttribute("active", "catalog")
        model.addAttribute("shop", shop)
        model.addAttribute("money", MoneyView(shop.business.currency))
        model.addAttribute("editing", edit?.let { shop.product(it) })
        model.addAttribute("delivery", shop.delivery)
        return "console/catalog"
    }

    @PostMapping("/products")
    fun saveProduct(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam(required = false) id: UUID?, @RequestParam name: String, @RequestParam price: String,
        @RequestParam(defaultValue = "") colours: String, @RequestParam(defaultValue = "") sizes: String,
        @RequestParam(defaultValue = "") aliases: String, @RequestParam(defaultValue = "0") stock: String,
        @RequestParam params: Map<String, String>,
    ): String {
        val priceMinor = ProductCsv.parsePrice(price)
        val stockN = stock.trim().ifEmpty { "0" }.toIntOrNull()
        when {
            name.isBlank() -> flash.addFlashAttribute("error", "Give the product a name.")
            priceMinor == null -> flash.addFlashAttribute("error", "Price must be a number, like 250 or 90.50.")
            stockN == null || stockN < 0 -> flash.addFlashAttribute("error", "Stock must be a whole number.")
            else -> {
                val variantStock = params.filterKeys { it.startsWith("stock_") }.mapNotNull { (k, v) ->
                    val vid = runCatching { UUID.fromString(k.removePrefix("stock_")) }.getOrNull()
                    val n = v.trim().toIntOrNull()?.takeIf { it >= 0 }
                    val shown = params["shown_${k.removePrefix("stock_")}"]?.trim()?.toIntOrNull()
                    if (vid != null && n != null) vid to StockEdit(shown, n) else null
                }.toMap()
                try {
                    admin.saveProduct(
                        seller.businessId,
                        ProductInput(
                            id, name, priceMinor, ShopAdminRepository.splitList(aliases), ShopAdminRepository.splitList(colours),
                            ShopAdminRepository.splitList(sizes), stockN, variantStock,
                        ),
                    )
                } catch (e: IllegalArgumentException) {
                    flash.addFlashAttribute("error", "That product isn't in your shop any more.")
                    return "redirect:/console/catalog"
                }
                flash.addFlashAttribute("notice", "Saved ${name.trim()}.")
                return "redirect:/console/catalog"
            }
        }
        return if (id != null) "redirect:/console/catalog?edit=$id" else "redirect:/console/catalog"
    }

    @PostMapping("/products/{id}/delete")
    fun deleteProduct(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable id: UUID, flash: RedirectAttributes): String {
        admin.deactivateProduct(seller.businessId, id)
        flash.addFlashAttribute("notice", "Product removed. Customers won't see it any more.")
        return "redirect:/console/catalog"
    }

    @PostMapping("/products/import")
    fun importCsv(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam file: MultipartFile, flash: RedirectAttributes): String {
        if (file.isEmpty || file.size > MAX_CSV_BYTES) {
            flash.addFlashAttribute("error", if (file.isEmpty) "Choose a CSV file first." else "That file is too big (1 MB at most).")
            return "redirect:/console/catalog"
        }
        val result = ProductCsv.parse(file.bytes.toString(Charsets.UTF_8))
        for (p in result.products) {
            admin.saveProduct(
                seller.businessId,
                ProductInput(admin.productIdByName(seller.businessId, p.name), p.name, p.priceMinor, p.aliases, p.colours, p.sizes,
                    stock = p.stock ?: 0, existingStock = p.stock),
            )
        }
        flash.addFlashAttribute("notice", "Imported ${result.products.size} product${if (result.products.size == 1) "" else "s"}.")
        if (result.errors.isNotEmpty()) flash.addFlashAttribute("importErrors", result.errors)
        return "redirect:/console/catalog"
    }

    @GetMapping("/products/template.csv")
    @ResponseBody
    fun csvTemplate(): ResponseEntity<String> = ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"products.csv\"")
        .contentType(MediaType("text", "csv"))
        .body(ProductCsv.TEMPLATE)

    @PostMapping("/zones")
    fun saveZone(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam name: String, @RequestParam fee: String, flash: RedirectAttributes): String {
        val feeMinor = ProductCsv.parsePrice(fee)
        if (name.isBlank() || feeMinor == null) {
            flash.addFlashAttribute("error", "Give the delivery area a name and a fee (0 for free delivery).")
        } else {
            admin.saveZone(seller.businessId, name, feeMinor)
            flash.addFlashAttribute("notice", "Delivery area ${name.trim()} saved.")
        }
        return "redirect:/console/catalog#delivery"
    }

    /** P D.9: nationwide by bus, or specific locations only. */
    @PostMapping("/delivery")
    fun saveDelivery(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam coverage: String, @RequestParam(defaultValue = "") stationFee: String,
    ): String {
        val c = DeliveryCoverage.entries.firstOrNull { it.name == coverage }
        val fee = stationFee.trim().ifEmpty { "0" }.let { ProductCsv.parsePrice(it) }
        when {
            c == null -> flash.addFlashAttribute("error", "Choose where you deliver.")
            c == DeliveryCoverage.NATIONWIDE && fee == null -> flash.addFlashAttribute("error", "The bus station fee must be a number, like 20 (0 if free).")
            else -> {
                val current = admin.profile(seller.businessId).delivery
                // The station fee only applies to nationwide shops; keep it for when they switch back.
                admin.setDelivery(seller.businessId, DeliveryRules(c, if (c == DeliveryCoverage.NATIONWIDE) fee!! else current.stationFeeMinor))
                flash.addFlashAttribute("notice", if (c == DeliveryCoverage.NATIONWIDE) "Saved: you deliver nationwide." else "Saved: you deliver to your areas only.")
            }
        }
        return "redirect:/console/catalog#delivery"
    }

    @PostMapping("/zones/{id}/delete")
    fun deleteZone(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable id: UUID): String {
        admin.removeZone(seller.businessId, id)
        return "redirect:/console/catalog#delivery"
    }

    // ---- Test chat and go live (S.5) ----

    @GetMapping("/test")
    fun test(@AuthenticationPrincipal seller: SellerPrincipal, model: Model): String {
        model.addAttribute("active", "test")
        model.addAttribute("history", testChat.history(seller.businessId, seller.userId))
        model.addAttribute("voiceEnabled", voice.enabled)
        model.addAttribute("voiceMaxSeconds", voice.maxSeconds)
        return "console/test"
    }

    /** htmx: one test-chat turn. Returns the customer's bubble and the agent's replies to append. */
    @PostMapping("/test/send")
    fun testSend(
        @AuthenticationPrincipal seller: SellerPrincipal, model: Model,
        @RequestParam(defaultValue = "") text: String, @RequestParam(required = false) replyId: String?,
        @RequestHeader(name = "HX-Request", required = false) htmx: String?,
    ): String {
        val said = text.trim().take(1000)
        if (said.isEmpty()) return if (htmx != null) "console/fragments :: empty" else "redirect:/console/test"
        model.addAttribute("said", said)
        return turn(seller, model, htmx) { testChat.send(it, seller.userId, said, replyId?.takeIf { id -> id.isNotBlank() }) }
    }

    /** htmx: a voice note recorded in the test chat (P4.1). Same reply fragment as a typed turn. */
    @PostMapping("/test/voice")
    fun testVoice(
        @AuthenticationPrincipal seller: SellerPrincipal, model: Model,
        @RequestParam audio: MultipartFile,
        @RequestHeader(name = "HX-Request", required = false) htmx: String?,
    ): String {
        if (audio.isEmpty) return if (htmx != null) "console/fragments :: empty" else "redirect:/console/test"
        model.addAttribute("voice", true)
        return turn(seller, model, htmx) { testChat.sendVoice(it, seller.userId, audio.bytes, audio.contentType) }.also {
            val heard = (model.getAttribute("result") as TestTurnResult).heard
            model.addAttribute("heard", heard?.transcript)
            model.addAttribute("heardIn", heard?.takeIf { h -> h.listenMs > 0 }?.let { h -> "%.1f s".format(h.listenMs / 1000.0) })
            model.addAttribute("heardProblem", when (heard?.problem) {
                VoiceProblem.OFF -> "Voice notes are turned off (VOICE_ENABLED)"
                VoiceProblem.TOO_LONG -> "Too long to listen to"
                VoiceProblem.NO_SPEECH -> "Couldn't make out any words"
                null -> if (heard == null) "Couldn't make out any words" else null
            })
        }
    }

    /** Runs a test-chat turn and fills the reply fragment's model; a failed turn shows "couldn't answer". */
    private fun turn(seller: SellerPrincipal, model: Model, htmx: String?, run: (Business) -> TestTurnResult): String {
        val business = business(seller)
        val result = try {
            run(business)
        } catch (e: Exception) {
            log.error("Test chat turn failed for business {}", business.id, e)
            null
        }
        model.addAttribute("result", result ?: TestTurnResult(emptyList(), false))
        if (htmx == null) return "redirect:/console/test"
        model.addAttribute("failed", result == null)
        model.addAttribute("active", "test")
        model.addAttribute("replies", result?.replies ?: emptyList<CapturedReply>())
        model.addAttribute("testOrderConfirmed", result?.testOrderConfirmed == true)
        model.addAttribute("status", shell.status(seller.businessId))
        return "console/fragments :: turn"
    }

    @PostMapping("/test/reset")
    fun testReset(@AuthenticationPrincipal seller: SellerPrincipal): String {
        testChat.reset(seller.businessId, seller.userId)
        return "redirect:/console/test"
    }

    @PostMapping("/live")
    fun setLive(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam live: Boolean, flash: RedirectAttributes): String {
        val s = shell.status(seller.businessId)
        if (live && !s.canGoLive) {
            flash.addFlashAttribute("error", "Finish the checklist first.")
        } else {
            admin.setAgentEnabled(seller.businessId, live)
            log.info("Business {} is now {}", seller.businessId, if (live) "live" else "paused")
            flash.addFlashAttribute("notice", if (live) "You're live! Your assistant now answers customers on WhatsApp." else "Paused. Customers' messages wait for you.")
        }
        return "redirect:/console/test"
    }

    // ---- helpers ----

    private fun business(seller: SellerPrincipal): Business = checkNotNull(businesses.findById(seller.businessId)) { "Seller's business is gone" }

    private fun greeting(business: Business, name: String): String =
        ReplyComposer(ShopContext(business.copy(name = name.trim().ifEmpty { "your shop" }), null, null, emptyList(), emptyList())).greet().content

    private companion object {
        const val MAX_CSV_BYTES = 1_000_000L
    }
}

/** Formats minor units in templates: ${money.format(p.priceMinor)}, ${money.major(p.priceMinor)} for inputs. */
class MoneyView(private val currency: String) {
    fun format(minor: Long): String = Money.format(minor, currency)
    fun major(minor: Long): String = java.math.BigDecimal.valueOf(minor, 2).stripTrailingZeros().toPlainString()
}
