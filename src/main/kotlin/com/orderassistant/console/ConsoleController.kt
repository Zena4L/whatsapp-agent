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

/** One row of the product form's options (Phase C.1): the name and its choices as typed, with example placeholders. */
data class OptionRow(val name: String, val values: String, val namePlaceholder: String, val valuesPlaceholder: String) {
    companion object {
        private val examples = listOf("Colour" to "Black, White", "Size" to "40, 41, 42", "Length" to "12 inch, 14 inch")

        /**
         * The product's options, then empty rows, [ProductOptions.MAX] in all. A new product's examples come from the
         * shop type's preset (Phase C.6) when it has options.
         */
        fun rows(options: List<com.orderassistant.shop.ProductOption>?, suggested: List<Pair<String, String>> = emptyList()): List<OptionRow> {
            val shown = (suggested.takeIf { options == null && it.isNotEmpty() } ?: examples).let { it + examples.drop(it.size) }
            return shown.mapIndexed { i, (n, v) ->
                val o = options?.getOrNull(i)
                OptionRow(o?.name.orEmpty(), o?.values?.joinToString(", ").orEmpty(), "e.g. $n", "e.g. $v")
            }.take(ProductOptions.MAX)
        }
    }
}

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
    private val photos: com.orderassistant.photos.PhotoRepository,
    private val customerPhotos: com.orderassistant.photos.CustomerPhotos,
    private val whatsApp: com.orderassistant.whatsapp.WhatsAppClient,
    private val whatsAppProps: com.orderassistant.whatsapp.WhatsAppProperties,
    private val billing: com.orderassistant.billing.BillingService,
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
        model.addAttribute("connectChecksToken", checksToken())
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
        val check = checksToken()
        if (check && token.isEmpty()) {
            flash.addFlashAttribute("error", "Paste the access token for this number. We check it with Meta before connecting.")
            return "redirect:/console/connect"
        }
        if (token.isNotEmpty() && !cipher.configured) {
            flash.addFlashAttribute("error", "This server has no APP_ENCRYPTION_KEY, so it can't store a token.")
            return "redirect:/console/connect"
        }
        // SEC.8: the token must really control this number, or a shop could take over a number by typing its id.
        // Skipped against a local fake Graph API (dev testing), where nothing reaches Meta.
        var shownPhone = displayPhone.trim().ifEmpty { null }
        if (check) {
            val verified = try {
                whatsApp.verifyNumber(id, token)
            } catch (e: Exception) {
                log.info("Manual connect for business {} refused: number {} not confirmed ({}: {})", seller.businessId, id, e.javaClass.simpleName, e.message?.take(200))
                flash.addFlashAttribute("error", connectError(e))
                return "redirect:/console/connect"
            }
            shownPhone = verified.displayPhoneNumber?.takeIf { it.isNotBlank() } ?: shownPhone
        }
        try {
            accounts.connect(seller.businessId, id, shownPhone, token.ifEmpty { null }?.let(cipher::encrypt), "MANUAL")
        } catch (e: PhoneNumberTakenException) {
            flash.addFlashAttribute("error", "That number is already connected to another shop.")
            return "redirect:/console/connect"
        }
        flash.addFlashAttribute("notice", "WhatsApp number connected.")
        return "redirect:/console/connect"
    }

    private fun checksToken() = props.verifyManualConnect ?: !whatsAppProps.localGraph

    /** Says which part failed, so a setup problem isn't reported as a bad token. */
    private fun connectError(e: Exception): String = when (e) {
        is IllegalStateException -> "This server isn't set up to reach Meta yet: WHATSAPP_GRAPH_API_VERSION is missing."
        is com.orderassistant.whatsapp.WhatsAppApiException ->
            "Meta didn't accept that token for that phone number id. Check both on your Meta app's API Setup page."
        else -> "We couldn't reach Meta to check the token. Try again in a minute."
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
        val editing = edit?.let { shop.product(it) }
        model.addAttribute("editing", editing)
        // Phase C.7: photos and the tap-to-order link.
        model.addAttribute("withPhotos", photos.withPhotos(shop.business.id))
        val phone = accounts.find(shop.business.id)?.displayPhone
        model.addAttribute("orderLink", editing?.let { com.orderassistant.shop.TapToOrder.link(phone, it) })
        model.addAttribute("orderCaption", editing?.let { p -> com.orderassistant.shop.TapToOrder.link(phone, p)?.let { com.orderassistant.shop.TapToOrder.caption(p, shop.business.currency, it) } })
        // Phase C.6: a new product starts as the shop type's kind of product (mode and terms); names and values are only examples.
        val suggested = if (editing == null) shops.shopType(shop.business.id)?.let(com.orderassistant.shop.Presets::of)?.product else null
        model.addAttribute("suggested", suggested)
        model.addAttribute("optionRows", OptionRow.rows(editing?.options, suggested?.options.orEmpty()))
        val money = MoneyView(shop.business.currency)
        model.addAttribute("selling", if (editing == null && suggested != null) SellingForm.suggested(suggested) else SellingForm.of(editing?.selling) { money.major(it) })
        model.addAttribute("modes", SellingModeChoice.all)
        model.addAttribute("terms", CatalogTerms(money))
        model.addAttribute("delivery", shop.delivery)
        return "console/catalog"
    }

    /** Phase C.7: a product photo, resized to a small JPEG; it helps the assistant tell which product a customer's photo shows. */
    @PostMapping("/products/{id}/photo")
    fun savePhoto(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable id: UUID, @RequestParam photo: MultipartFile, flash: RedirectAttributes): String {
        val jpeg = if (photo.isEmpty || photo.size > com.orderassistant.photos.PhotoResizer.MAX_UPLOAD_BYTES) null
        else com.orderassistant.photos.PhotoResizer.toJpeg(photo.bytes)
        when {
            photo.isEmpty -> flash.addFlashAttribute("error", "Choose a photo first.")
            photo.size > com.orderassistant.photos.PhotoResizer.MAX_UPLOAD_BYTES -> flash.addFlashAttribute("error", "That photo is too big. Use one under 8 MB.")
            jpeg == null -> flash.addFlashAttribute("error", "That file isn't a photo we can read. Use a JPEG or PNG.")
            else -> try {
                photos.save(seller.businessId, id, jpeg)
                flash.addFlashAttribute("notice", "Photo saved.")
            } catch (e: IllegalArgumentException) {
                flash.addFlashAttribute("error", "That product isn't in your shop any more.")
                return "redirect:/console/catalog"
            }
        }
        return "redirect:/console/catalog?edit=$id"
    }

    @PostMapping("/products/{id}/photo/remove")
    fun removePhoto(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable id: UUID, flash: RedirectAttributes): String {
        photos.remove(seller.businessId, id)
        flash.addFlashAttribute("notice", "Photo removed.")
        return "redirect:/console/catalog?edit=$id"
    }

    @GetMapping("/products/{id}/photo")
    fun photo(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable id: UUID): org.springframework.http.ResponseEntity<ByteArray> {
        val bytes = photos.photo(seller.businessId, id) ?: return org.springframework.http.ResponseEntity.notFound().build()
        return org.springframework.http.ResponseEntity.ok().contentType(org.springframework.http.MediaType.IMAGE_JPEG)
            .cacheControl(org.springframework.http.CacheControl.noCache().cachePrivate()).body(bytes)
    }

    @PostMapping("/products")
    fun saveProduct(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam(required = false) id: UUID?, @RequestParam name: String, @RequestParam price: String,
        @RequestParam(defaultValue = "") aliases: String, @RequestParam(defaultValue = "0") stock: String,
        @RequestParam params: Map<String, String>,
    ): String {
        val priceMinor = ProductCsv.parsePrice(price)
        val stockN = stock.trim().ifEmpty { "0" }.toIntOrNull()
        val options = ProductOptions.clean(optionsFrom(params))
        val selling = priceMinor?.let { SellingTerms.clean(params, it) }
        when {
            name.isBlank() -> flash.addFlashAttribute("error", "Give the product a name.")
            priceMinor == null || selling == null -> flash.addFlashAttribute("error", "Price must be a number, like 250 or 90.50.")
            stockN == null || stockN < 0 -> flash.addFlashAttribute("error", "Stock must be a whole number.")
            options.isFailure -> flash.addFlashAttribute("error", options.exceptionOrNull()!!.message)
            selling.isFailure -> flash.addFlashAttribute("error", selling.exceptionOrNull()!!.message)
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
                            id, name, priceMinor, ShopAdminRepository.splitList(aliases), options.getOrThrow(), stockN, variantStock,
                            selling = selling.getOrThrow(),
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

    /**
     * The product form's options: rows option1_name / option1_values ... (values comma-separated), then the older
     * `colours` and `sizes` fields as "Colour" and "Size", so a form from before Phase C.1 still saves.
     */
    private fun optionsFrom(params: Map<String, String>): List<Pair<String, List<String>>> =
        (1..ProductOptions.MAX + 1).map { n -> params["option${n}_name"].orEmpty() to ShopAdminRepository.splitList(params["option${n}_values"].orEmpty()) } +
            listOf("Colour" to ShopAdminRepository.splitList(params["colours"].orEmpty()), "Size" to ShopAdminRepository.splitList(params["sizes"].orEmpty()))
                .filter { it.second.isNotEmpty() }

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
        val errors = result.errors.toMutableList()
        var imported = 0
        for (p in result.products) {
            val cleaned = ProductOptions.clean(p.options)
            if (cleaned.isFailure) { errors += "${p.name}: ${cleaned.exceptionOrNull()!!.message}"; continue }
            val options = cleaned.getOrThrow()
            admin.saveProduct(
                seller.businessId,
                ProductInput(admin.productIdByName(seller.businessId, p.name), p.name, p.priceMinor, p.aliases, options,
                    stock = p.stock ?: 0, existingStock = p.stock),
            )
            imported++
        }
        flash.addFlashAttribute("notice", "Imported $imported product${if (imported == 1) "" else "s"}.")
        if (errors.isNotEmpty()) flash.addFlashAttribute("importErrors", errors)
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

    /** Phase C.3: opening hours for bookings, and how many customers can be served at once. */
    @PostMapping("/hours")
    fun saveHours(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes, @RequestParam params: Map<String, String>): String {
        HoursRow.parse(params).fold(
            { (hours, capacity) ->
                admin.saveHours(seller.businessId, hours, capacity)
                flash.addFlashAttribute("notice", if (hours.isEmpty()) "Saved: closed every day, so services can't be booked." else "Saved your opening hours.")
            },
            { flash.addFlashAttribute("error", it.message) },
        )
        return "redirect:/console/settings#hours"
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
        // P9.5a: the record button shows only when this shop's voice notes are listened to (plan, switch and VOICE_ENABLED).
        model.addAttribute("voiceEnabled", voice.enabled && billing.voiceAllowed(seller.businessId, shops.rules(seller.businessId)))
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
                VoiceProblem.OFF -> "Voice notes are off for this shop (plan or Plan page switch)"
                VoiceProblem.TOO_LONG -> "Too long to listen to"
                VoiceProblem.NO_SPEECH -> "Couldn't make out any words"
                null -> if (heard == null) "Couldn't make out any words" else null
            })
        }
    }

    /** htmx: a photo sent in the test chat (Phase C.7), with the typed text as its caption. */
    @PostMapping("/test/photo")
    fun testPhoto(
        @AuthenticationPrincipal seller: SellerPrincipal, model: Model,
        @RequestParam photo: MultipartFile, @RequestParam(defaultValue = "") caption: String,
        @RequestHeader(name = "HX-Request", required = false) htmx: String?,
    ): String {
        if (photo.isEmpty || photo.size > com.orderassistant.photos.PhotoResizer.MAX_UPLOAD_BYTES) return if (htmx != null) "console/fragments :: empty" else "redirect:/console/test"
        model.addAttribute("photo", true)
        model.addAttribute("said", caption.trim().take(1000).ifEmpty { null })
        return turn(seller, model, htmx) { testChat.sendPhoto(it, seller.userId, photo.bytes, caption) }.also {
            val result = model.getAttribute("result") as TestTurnResult
            val shop = shops.load(business(seller))
            model.addAttribute("seenText", when {
                !photosEnabled() -> "Photos are turned off (VISION_ENABLED)"
                result.seen?.code != null -> "Matched: ${shop.product(result.seen.code)?.name ?: result.seen.code}"
                result.seen?.candidates?.isNotEmpty() == true -> "Not sure: could be ${result.seen.candidates.mapNotNull { c -> shop.product(c)?.name }.joinToString(", ")}"
                result.seen != null -> "Didn't match any product"
                else -> null
            })
        }
    }

    private fun photosEnabled() = customerPhotos.enabled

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

/** The product form's "How is it sold?" choices, with a one-line explanation each (Phase C.2). */
data class SellingModeChoice(val value: String, val label: String, val hint: String) {
    companion object {
        val all = listOf(
            SellingModeChoice("STOCK", "From stock", "You keep a count; it goes down as customers confirm."),
            SellingModeChoice("ONE_OFF", "One of a kind", "One piece of each option (thrift, handmade). Sold means gone."),
            SellingModeChoice("MADE_TO_ORDER", "Made to order", "Food, cakes, sewing: no stock count, ready in a few days."),
            SellingModeChoice("PRE_ORDER", "Pre-order", "You order it in after the customer does, with a deposit first."),
            SellingModeChoice("SERVICE", "Service", "Customers book a time: braiding, nails, make-up, repairs."),
        )
    }
}

/** A product's selling terms in a few words for the seller's product list (Phase C.2). */
class CatalogTerms(private val money: MoneyView) {
    fun of(p: com.orderassistant.shop.ShopProduct): List<String> {
        val s = p.selling
        val mode = when (s.mode) {
            com.orderassistant.shop.SellingMode.STOCK -> null
            com.orderassistant.shop.SellingMode.ONE_OFF -> "One of a kind"
            com.orderassistant.shop.SellingMode.MADE_TO_ORDER -> listOfNotNull(
                "Made to order", s.leadDays?.let { if (it == 0) "ready the same day" else "ready in $it day${if (it == 1) "" else "s"}" },
                s.dailyCap?.let { "up to $it a day" + (p.leftToday?.let { left -> " ($left left today)" } ?: "") },
            ).joinToString(" · ")
            com.orderassistant.shop.SellingMode.PRE_ORDER -> listOfNotNull(
                "Pre-order", s.arrivesOn?.let { "arrives around $it" } ?: s.arrivesInDays?.let { "arrives in $it days" },
                s.depositPercent.takeIf { it > 0 }?.let { "$it% deposit" },
            ).joinToString(" · ")
            com.orderassistant.shop.SellingMode.SERVICE -> listOf(
                "Service", com.orderassistant.agent.duration(p.minutes),
                when (s.serviceAt) {
                    com.orderassistant.shop.ServiceAt.SHOP -> "at the shop"
                    com.orderassistant.shop.ServiceAt.HOME -> "at the customer's home"
                    com.orderassistant.shop.ServiceAt.BOTH -> "at the shop or at home"
                },
            ).joinToString(" · ")
        }
        return listOfNotNull(
            mode,
            s.priceBreaks.takeIf { it.isNotEmpty() }?.joinToString(", ") { "${it.minQty}+ at ${money.format(it.priceMinor)}" },
            s.details.takeIf { it.isNotEmpty() }?.let { "Asks for: " + it.joinToString(", ") { d -> d.lowercase() } },
        )
    }
}

/** One day of the opening-hours form (Phase C.3). */
data class HoursRow(val day: Int, val label: String, val open: String, val close: String, val closed: Boolean) {
    companion object {
        fun rows(hours: List<com.orderassistant.shop.DayHours>): List<HoursRow> = java.time.DayOfWeek.entries.map { d ->
            val h = hours.firstOrNull { it.day == d.value }
            HoursRow(d.value, d.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH), h?.open ?: "09:00", h?.close ?: "18:00", h == null)
        }

        /** The form back to hours and capacity; refuses a day that closes before it opens. */
        fun parse(params: Map<String, String>): Result<Pair<List<com.orderassistant.shop.DayHours>, Int>> {
            fun fail(m: String) = Result.failure<Pair<List<com.orderassistant.shop.DayHours>, Int>>(IllegalArgumentException(m))
            val capacity = params["capacity"]?.trim()?.toIntOrNull() ?: return fail("Bookings at the same time must be a whole number.")
            if (capacity !in 1..50) return fail("Bookings at the same time: between 1 and 50.")
            val hours = java.time.DayOfWeek.entries.mapNotNull { d ->
                if (params["closed_${d.value}"] != null) return@mapNotNull null
                val name = d.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)
                val open = params["open_${d.value}"]?.let { runCatching { java.time.LocalTime.parse(it.trim()) }.getOrNull() } ?: return fail("Give $name an opening time, or tick Closed.")
                val close = params["close_${d.value}"]?.let { runCatching { java.time.LocalTime.parse(it.trim()) }.getOrNull() } ?: return fail("Give $name a closing time, or tick Closed.")
                if (!close.isAfter(open)) return fail("$name closes before it opens.")
                com.orderassistant.shop.DayHours(d.value, open.toString(), close.toString())
            }
            return Result.success(hours to capacity)
        }
    }
}
