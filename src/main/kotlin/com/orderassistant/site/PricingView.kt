package com.orderassistant.site

import com.orderassistant.billing.BillingProperties
import com.orderassistant.billing.Plan
import com.orderassistant.billing.PlanCode
import com.orderassistant.billing.Plans
import com.orderassistant.shop.Money
import java.text.NumberFormat
import java.util.Locale

/** One plan on the landing page. */
data class PriceCard(
    /** STARTER / BUSINESS / PRO: the sign-up link's `?plan=` (P9.5f). */
    val code: String,
    val name: String,
    /** "GHS 249" */
    val price: String,
    /** "a month" */
    val per: String,
    /** "2,000 AI replies a month" */
    val replies: String,
    val features: List<String>,
    /** Drawn with the strong border: the first plan with voice notes. */
    val highlight: Boolean,
    /** Short label on the highlighted card, or null. */
    val tag: String?,
)

data class Pricing(val trial: String, val cards: List<PriceCard>, val topUp: String, val unit: String)

/**
 * P9.5: the landing page's pricing section, written in code from `app.billing` (prices approved by the human
 * 2027-01-01). The page shows only these values, so the config and the page can't disagree.
 */
object PricingView {
    private val count = NumberFormat.getIntegerInstance(Locale.UK)

    fun of(plans: Plans, props: BillingProperties): Pricing {
        val payable = plans.payable()
        val firstVoice = payable.firstOrNull { it.voice }?.code
        val trial = plans.of(PlanCode.TRIAL)
        return Pricing(
            trial = "Start with a free ${trial.days}-day trial: ${count.format(trial.replies)} AI replies" +
                (if (trial.voice) ", voice notes included" else "") + ". No payment needed to try it.",
            cards = payable.map { card(it, props.currency, it.code == firstVoice) },
            topUp = "Need more in a busy month? Top up ${Money.format(props.topUpPriceMinor, props.currency)} for " +
                "${count.format(props.topUpReplies)} more replies, kept until your plan ends.",
            unit = "An AI reply is one customer message the assistant answers, in text, voice or a photo. " +
                "Your own replies and your test chats are free.",
        )
    }

    private fun card(plan: Plan, currency: String, highlight: Boolean): PriceCard {
        val per = if (plan.days == 30) "a month" else "every ${plan.days} days"
        return PriceCard(
            code = plan.code.name,
            name = plan.label,
            price = Money.format(plan.priceMinor, currency),
            per = per,
            replies = "${count.format(plan.replies)} AI replies $per",
            features = listOf(
                "Text orders in English, Twi and Pidgin",
                "Finds products from customers' photos",
                if (plan.voice) "Listens to voice notes" else "No voice notes (customers are asked to type)",
            ),
            highlight = highlight,
            tag = if (highlight) "Voice notes included" else null,
        )
    }
}
