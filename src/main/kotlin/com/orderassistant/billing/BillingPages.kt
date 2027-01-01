package com.orderassistant.billing

import com.orderassistant.shop.Money
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale

/** What the checkout page shows for one purchase (P9.5f). */
data class CheckoutView(
    /** PLAN or TOPUP. */
    val kind: String,
    val plan: PlanCode?,
    /** "Business plan" / "Top-up: 300 AI replies" */
    val title: String,
    /** "GHS 249" */
    val amount: String,
    val amountMinor: Long,
    /** What paying does, in one or two sentences. */
    val whatHappens: String,
    val appliedAs: AppliedAs,
)

/** A queued period, as the Plan page lists it. */
data class UpcomingView(val plan: String, val from: String, val to: String)

/** One plan card on the Plan page: [action] is the button text, from what paying for it now would do. */
data class PlanCardView(
    val code: PlanCode,
    val label: String,
    val price: String,
    val replies: String,
    val voice: Boolean,
    val current: Boolean,
    val action: String,
)

/** One row of the payments table. */
data class PaymentRow(val date: String, val what: String, val amount: String, val ref: String, val status: String)

/** One line of the billing history. */
data class EventRow(val date: String, val text: String)

/** P9.5f: the checkout and Plan page wording, written in code from the plans and periods (unit-tested). */
object BillingPages {
    private val count = NumberFormat.getIntegerInstance(Locale.UK)

    fun checkout(kind: String, plan: Plan?, sub: Subscription, plans: Plans, props: BillingProperties): CheckoutView {
        if (kind == "TOPUP") return CheckoutView(
            "TOPUP", null, "Top-up: ${count.format(props.topUpReplies)} AI replies", Money.format(props.topUpPriceMinor, props.currency),
            props.topUpPriceMinor,
            "${count.format(props.topUpReplies)} more AI replies for this period, kept while your plan carries on without a break.",
            AppliedAs.TOPUP,
        )
        val p = requireNotNull(plan)
        val change = Billing.planChange(sub.periods, p, sub.now)
        val replies = "${count.format(p.replies)} AI replies"
        val until = Billing.day(change.insert.endsAt)
        val from = Billing.day(change.insert.startsAt)
        val current = plans.of(sub.state.plan).label
        val text = when (change.appliedAs) {
            AppliedAs.START -> "${p.label} starts as soon as you pay, with $replies until $until." +
                (if (sub.onTrial) " Your free trial ends then." else "")
            AppliedAs.RENEW -> "Your next ${p.label} period starts when the current one ends, on $from, and runs to $until with $replies."
            AppliedAs.UPGRADE -> "${p.label} starts as soon as you pay, with $replies until $until. Your $current period ends when you pay (no credit for its unused days)."
            AppliedAs.DOWNGRADE -> "${p.label} starts when your $current period ends, on $from, and runs to $until with $replies." +
                (if (!p.voice && sub.effective.voice) " Voice notes stop then." else "")
            AppliedAs.TOPUP -> error("not a plan")
        }
        return CheckoutView("PLAN", p.code, "${p.label} plan", Money.format(p.priceMinor, props.currency), p.priceMinor, text, change.appliedAs)
    }

    fun upcoming(periods: List<Period>, now: Instant, plans: Plans): List<UpcomingView> =
        periods.filter { it.startsAt.isAfter(now) }.sortedBy { it.startsAt }
            .map { UpcomingView(plans.of(it.plan).label, Billing.day(it.startsAt), Billing.day(it.endsAt)) }

    fun cards(sub: Subscription, plans: Plans, props: BillingProperties): List<PlanCardView> = plans.payable().map { p ->
        val current = sub.active && !sub.onTrial && sub.state.plan == p.code
        val action = when (Billing.planChange(sub.periods, p, sub.now).appliedAs) {
            AppliedAs.START -> "Choose ${p.label}"
            AppliedAs.RENEW -> "Pay for next period"
            AppliedAs.UPGRADE -> "Upgrade now"
            AppliedAs.DOWNGRADE -> "Switch at renewal"
            AppliedAs.TOPUP -> error("not a plan")
        }
        PlanCardView(p.code, p.label, Money.format(p.priceMinor, props.currency), "${count.format(p.replies)} AI replies", p.voice, current, action)
    }

    fun payments(claims: List<PaymentClaim>, plans: Plans, props: BillingProperties): List<PaymentRow> = claims.map { c ->
        val what = if (c.kind == "TOPUP") "Top-up" else c.plan?.let { "${plans.of(it).label} plan" } ?: "Plan"
        val status = when (c.status) {
            "PENDING" -> "Being checked"
            "CONFIRMED" -> "Confirmed"
            "REJECTED" -> "Not found"
            else -> c.status
        }
        PaymentRow(Billing.day(c.createdAt), what, Money.format(c.amountMinor, props.currency), c.momoRef, status)
    }

    fun events(events: List<BillingEvent>, plans: Plans): List<EventRow> = events.map { e ->
        fun label(code: String?) = code?.let(PlanCode::of)?.let { plans.of(it).label } ?: code ?: ""
        val first = e.detail?.substringBefore(' ')
        val text = when (e.kind) {
            "TRIAL_STARTED" -> "Free trial started" + (e.detail?.removePrefix("next plan ")?.let { ", then ${label(it)}" } ?: "")
            "TRIAL_ENDED" -> "Free trial ended (this WhatsApp number already had one)"
            "CLAIMED" -> "Payment sent for checking"
            "REJECTED" -> "Payment not found"
            "NEXT_PLAN" -> "Next plan set to ${label(e.detail)}"
            "CANCELLED" -> "Set not to renew"
            "START" -> "${label(first)} started"
            "RENEW" -> "${label(first)} renewed"
            "UPGRADE" -> "Upgraded to ${label(first)}"
            "DOWNGRADE" -> "${label(first)} booked for the next period"
            "TOPUP" -> "Top-up added"
            "TEST_PERIOD_ENDED" -> "Test: period ended"
            "TEST_REPLIES_USED" -> "Test: ${e.detail} AI replies counted"
            else -> e.kind.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
        EventRow(Billing.day(e.at), text)
    }

    /** The notice after a test checkout or a confirmed payment. */
    fun paidNotice(applied: AppliedAs, plan: Plan?): String = when (applied) {
        AppliedAs.START, AppliedAs.UPGRADE -> "Payment received. You're on ${plan!!.label} now."
        AppliedAs.RENEW -> "Payment received. Your next ${plan!!.label} period is booked."
        AppliedAs.DOWNGRADE -> "Payment received. ${plan!!.label} starts when your current period ends."
        AppliedAs.TOPUP -> "Payment received. Your top-up replies are ready."
    }
}
