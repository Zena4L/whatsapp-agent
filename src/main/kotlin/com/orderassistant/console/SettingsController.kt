package com.orderassistant.console

import com.orderassistant.shop.AwayMode
import com.orderassistant.shop.Haggling
import com.orderassistant.shop.Fulfilment
import com.orderassistant.shop.PaymentRules
import com.orderassistant.shop.ShopRepository
import com.orderassistant.shop.ShopRules
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.LocalTime

/** Phase C.4: the shop's rules and opening hours on one Settings page. Every rule is applied in code. */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/settings")
class SettingsController(private val admin: ShopAdminRepository, private val businesses: com.orderassistant.messaging.BusinessRepository, private val shops: ShopRepository) {

    @GetMapping
    fun settings(@AuthenticationPrincipal seller: SellerPrincipal, model: Model): String {
        val business = checkNotNull(businesses.findById(seller.businessId)) { "Seller's business is gone" }
        val shop = shops.load(business)
        val money = MoneyView(business.currency)
        model.addAttribute("active", "settings")
        model.addAttribute("currency", business.currency)
        model.addAttribute("hours", HoursRow.rows(shop.hours))
        model.addAttribute("capacity", shop.capacity)
        model.addAttribute("form", RulesForm.of(shop.rules) { money.major(it) })
        model.addAttribute("networks", RulesForm.NETWORKS)
        model.addAttribute("presets", com.orderassistant.shop.Presets.all)
        model.addAttribute("shopType", shops.shopType(seller.businessId)?.name)
        return "console/settings"
    }

    /** Phase C.6: fill the settings this shop hasn't set from a shop-type preset. */
    @PostMapping("/preset")
    fun preset(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes, @RequestParam(defaultValue = "") type: String): String {
        val t = com.orderassistant.shop.ShopType.of(type)
        if (t == null) {
            flash.addFlashAttribute("error", "Choose what kind of shop you have.")
        } else {
            admin.applyPreset(seller.businessId, t)
            flash.addFlashAttribute("notice", "Filled in the suggested settings for ${com.orderassistant.shop.Presets.of(t).label.lowercase()}. Anything you had already set is unchanged.")
        }
        return "redirect:/console/settings"
    }

    @PostMapping
    fun save(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes, @RequestParam params: Map<String, String>): String {
        RulesForm.parse(params).fold(
            {
                // P9.5a: the voice-note and photo switches are set on the Plan page; this form leaves them as they are.
                val current = shops.rules(seller.businessId)
                admin.saveRules(seller.businessId, it.copy(voiceNotes = current.voiceNotes, photos = current.photos))
                flash.addFlashAttribute("notice", "Saved your shop rules.")
            },
            { flash.addFlashAttribute("error", it.message) },
        )
        return "redirect:/console/settings"
    }
}

/** The Settings form's values as text, for filling the form back in. */
data class RulesForm(
    val away: String, val awayMessage: String, val minimum: String, val cutOff: String, val autoConfirmBelow: String,
    val handOffWords: String, val handOffAbove: String, val maxSameQuestion: String, val fulfilment: String, val pickupAddress: String,
    val momoNetwork: String, val momoNumber: String, val momoName: String, val payOnDelivery: Boolean, val bank: String,
    val depositPercent: String, val deliverBeforePaid: Boolean, val haggling: String = Haggling.FIXED.name,
) {
    companion object {
        val NETWORKS = listOf("MTN", "Telecel", "AirtelTigo")

        fun of(r: ShopRules, money: (Long) -> String) = RulesForm(
            r.away.name, r.awayMessage.orEmpty(), r.minimumOrderMinor.takeIf { it > 0 }?.let(money).orEmpty(), r.cutOff.orEmpty(),
            r.autoConfirmBelowMinor?.let(money).orEmpty(), r.handOffWords.joinToString(", "), r.handOffAboveMinor?.let(money).orEmpty(),
            r.maxSameQuestion.toString(), r.fulfilment.name, r.pickupAddress.orEmpty(),
            r.payment.momoNetwork.orEmpty(), r.payment.momoNumber.orEmpty(), r.payment.momoName.orEmpty(), r.payment.payOnDelivery,
            r.payment.bank.orEmpty(), r.payment.depositPercent.takeIf { it > 0 }?.toString().orEmpty(), r.payment.deliverBeforePaid,
            r.haggling.name,
        )

        /** The posted form to [ShopRules], or the first mistake in words the seller understands. */
        fun parse(params: Map<String, String>): Result<ShopRules> {
            fun fail(m: String) = Result.failure<ShopRules>(IllegalArgumentException(m))
            fun text(key: String, max: Int = ShopRules.MAX_TEXT) = params[key]?.trim()?.replace(Regex("\\s+"), " ")?.take(max)?.ifEmpty { null }
            fun amount(key: String, label: String): Result<Long?> {
                val raw = text(key) ?: return Result.success(null)
                val v = ProductCsv.parsePrice(raw) ?: return Result.failure(IllegalArgumentException("$label must be an amount, like 100."))
                return Result.success(v)
            }
            val away = AwayMode.entries.firstOrNull { it.name == params["away"] } ?: return fail("Choose what happens outside opening hours.")
            val awayMessage = params["away_message"]?.trim()?.ifEmpty { null }
            if (awayMessage != null && awayMessage.length > ShopRules.MAX_AWAY_MESSAGE) return fail("Keep the away message under ${ShopRules.MAX_AWAY_MESSAGE} characters.")
            val minimum = amount("minimum", "Minimum order").getOrElse { return fail(it.message!!) } ?: 0
            val autoBelow = amount("auto_confirm_below", "Auto-confirm under").getOrElse { return fail(it.message!!) }
            val handOffAbove = amount("hand_off_above", "Orders from").getOrElse { return fail(it.message!!) }
            val cutOff = text("cut_off")?.let { runCatching { LocalTime.parse(it) }.getOrNull() ?: return fail("Cut-off time must be a time, like 10:00.") }
            val words = ShopAdminRepository.splitList(params["hand_off_words"]).map { it.take(40) }
            if (words.size > ShopRules.MAX_WORDS) return fail("Up to ${ShopRules.MAX_WORDS} hand-off words.")
            val maxSame = params["max_same_question"]?.trim()?.toIntOrNull()?.takeIf { it in 1..5 } ?: return fail("Ask the same question 1 to 5 times before passing the chat to you.")
            val haggling = params["haggling"]?.let { h -> Haggling.entries.firstOrNull { it.name == h } ?: return fail("Choose what happens when a customer asks for a lower price.") } ?: Haggling.FIXED
            val fulfilment = Fulfilment.entries.firstOrNull { it.name == params["fulfilment"] } ?: return fail("Choose delivery, pickup or both.")
            val pickupAddress = text("pickup_address")
            if (fulfilment != Fulfilment.DELIVERY && pickupAddress == null) return fail("Give the pickup address customers come to.")
            val network = text("momo_network")?.takeIf { it in NETWORKS }
            val number = text("momo_number")?.replace(" ", "")
            if (number != null && !Regex("^\\+?[0-9]{9,13}$").matches(number)) return fail("The MoMo number must be a phone number, like 024 123 4567.")
            val deposit = text("deposit_percent")?.let { it.toIntOrNull()?.takeIf { d -> d in 0..100 } ?: return fail("Deposit is a percent, from 0 to 100.") } ?: 0
            return when {
                minimum < 0 -> fail("Minimum order can't be negative.")
                autoBelow != null && autoBelow <= 0 -> fail("Auto-confirm under: more than 0, or leave it empty.")
                handOffAbove != null && handOffAbove <= 0 -> fail("Orders from: more than 0, or leave it empty.")
                autoBelow != null && handOffAbove != null && autoBelow > handOffAbove -> fail("Orders you check yourself can't be ones confirmed without asking.")
                else -> Result.success(
                    ShopRules(
                        away = away, awayMessage = awayMessage, minimumOrderMinor = minimum, cutOff = cutOff?.toString(),
                        autoConfirmBelowMinor = autoBelow, handOffWords = words, handOffAboveMinor = handOffAbove, maxSameQuestion = maxSame,
                        fulfilment = fulfilment, pickupAddress = pickupAddress, haggling = haggling,
                        payment = PaymentRules(
                            momoNetwork = network, momoNumber = number, momoName = text("momo_name"), payOnDelivery = params["pay_on_delivery"] != null,
                            bank = text("bank"), depositPercent = deposit, deliverBeforePaid = params["deliver_before_paid"] != null,
                        ),
                    ),
                )
            }
        }
    }
}
