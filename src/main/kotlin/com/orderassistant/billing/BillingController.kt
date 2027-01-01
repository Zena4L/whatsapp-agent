package com.orderassistant.billing

import com.orderassistant.console.ConsolePage
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.console.ShopAdminRepository
import com.orderassistant.security.RateLimiter
import com.orderassistant.shop.ShopRepository
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.Duration

/**
 * P9.5a/f: the seller's Plan page and checkout. Nothing here writes periods: payments are applied by [BillingJobs]
 * (the operator's confirm, or the dev-only test checkout).
 *
 * `/console/billing` model: `meter` ([Meter]), `currentPlan` ([Plan], the last period's), `planActive`, `onTrial`, `grace`,
 * `plans` (payable [Plan]s), `nextPlan` ([PlanCode] or null; NONE = won't renew), `upcoming` ([UpcomingView]s),
 * `topUpPriceMinor`, `topUpReplies`, `topUpPrice`, `canTopUp`, `currency`, `payments` ([PaymentClaim]s), `pendingCount`,
 * `events` ([BillingEvent]s), `planCards` ([PlanCardView]s), `paymentRows` ([PaymentRow]s), `eventRows` ([EventRow]s), `voiceNotes` / `photos` (the seller's switches), `voiceLocked` (the plan has no voice: "Available
 * on Business"), `voiceAvailable`, `fakeCheckout`, `testTools`, and `billingNotice` from the console advice.
 *
 * `/console/billing/checkout?kind=PLAN&plan=BUSINESS` (or `kind=TOPUP`) model: `checkout` ([CheckoutView]),
 * `fakeCheckout` (true: a test "Pay" button; false: the MoMo number, `reference` and the transaction id form), `momoNumber`.
 */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/billing")
class BillingController(
    private val billing: BillingService,
    private val repo: BillingRepository,
    private val jobs: BillingJobs,
    private val shops: ShopRepository,
    private val admin: ShopAdminRepository,
    private val voice: org.springframework.beans.factory.ObjectProvider<com.orderassistant.listening.VoiceProperties>,
) {
    /** Payment attempts per shop: "I've paid" claims and test checkouts. */
    private val limiter = RateLimiter()

    @GetMapping
    fun page(@AuthenticationPrincipal seller: SellerPrincipal, model: Model): String {
        val id = seller.businessId
        val sub = billing.subscription(id)
        val meter = Billing.meter(billing.plan(sub.state), sub.state, sub.now, billing.props.grace)
        val rules = shops.rules(id)
        model.addAttribute("active", "billing")
        model.addAttribute("meter", meter)
        model.addAttribute("currentPlan", meter.plan)
        model.addAttribute("planActive", sub.active)
        model.addAttribute("onTrial", sub.onTrial)
        model.addAttribute("grace", sub.state.grace)
        model.addAttribute("plans", billing.plans.payable())
        model.addAttribute("nextPlan", sub.state.nextPlan)
        model.addAttribute("upcoming", BillingPages.upcoming(sub.periods, sub.now, billing.plans))
        model.addAttribute("topUpPriceMinor", billing.props.topUpPriceMinor)
        model.addAttribute("topUpReplies", billing.props.topUpReplies)
        model.addAttribute("currency", billing.props.currency)
        model.addAttribute("periodEndDay", Billing.day(meter.periodEndsAt))
        model.addAttribute("planCards", BillingPages.cards(sub, billing.plans, billing.props))
        model.addAttribute("topUpPrice", com.orderassistant.shop.Money.format(billing.props.topUpPriceMinor, billing.props.currency))
        model.addAttribute("canTopUp", sub.active && !sub.onTrial)
        model.addAttribute("paymentRows", BillingPages.payments(repo.payments(id), billing.plans, billing.props))
        model.addAttribute("eventRows", BillingPages.events(repo.events(id), billing.plans))
        model.addAttribute("payments", repo.payments(id))
        model.addAttribute("pendingCount", repo.pendingCount(id))
        model.addAttribute("events", repo.events(id))
        model.addAttribute("voiceNotes", rules.voiceNotes)
        model.addAttribute("photos", rules.photos)
        model.addAttribute("voiceLocked", !sub.effective.voice)
        model.addAttribute("voiceAvailable", voice.ifAvailable?.enabled ?: false)
        model.addAttribute("fakeCheckout", billing.props.fakeCheckout)
        model.addAttribute("testTools", billing.props.testTools)
        model.addAttribute("clockShifted", billing.clock.shifted)
        return "console/billing"
    }

    /** The payment page for a plan or a top-up: what paying does, then a test "Pay" (dev) or the MoMo instructions. */
    @GetMapping("/checkout")
    fun checkout(
        @AuthenticationPrincipal seller: SellerPrincipal, model: Model, flash: RedirectAttributes,
        @RequestParam(defaultValue = "PLAN") kind: String, @RequestParam(defaultValue = "") plan: String,
    ): String {
        val sub = billing.subscription(seller.businessId)
        problem(kind, plan, sub)?.let { flash.addFlashAttribute("error", it); return "redirect:/console/billing" }
        val chosen = PlanCode.of(plan)?.let(billing.plans::of)
        model.addAttribute("active", "billing")
        model.addAttribute("checkout", BillingPages.checkout(kind, if (kind == "PLAN") chosen else null, sub, billing.plans, billing.props))
        model.addAttribute("fakeCheckout", billing.props.fakeCheckout)
        model.addAttribute("momoNumber", billing.props.momoNumber)
        model.addAttribute("reference", billing.reference(seller.businessId))
        return "console/checkout"
    }

    /** Dev only: the test "Pay" button. Starts the plan (or adds the top-up) as a confirmed payment would; no money moves. */
    @PostMapping("/checkout")
    fun pay(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam(defaultValue = "PLAN") kind: String, @RequestParam(defaultValue = "") plan: String,
    ): String {
        val problem = when {
            !billing.props.fakeCheckout -> "Test payments are off. Pay by MoMo and tell us the transaction ID."
            else -> problem(kind, plan, billing.subscription(seller.businessId)) ?: limited(seller)
        }
        if (problem != null) {
            flash.addFlashAttribute("error", problem)
            return "redirect:/console/billing"
        }
        val code = if (kind == "PLAN") PlanCode.of(plan) else null
        val applied = jobs.fakeCheckout(seller.businessId, kind, code, seller.userId)
        flash.addFlashAttribute("notice", BillingPages.paidNotice(applied, code?.let(billing.plans::of)))
        return "redirect:/console/billing"
    }

    /** "I've paid" by MoMo: [kind] PLAN (with [plan]) or TOPUP, and the transaction id from the payment SMS. */
    @PostMapping("/paid")
    fun paid(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam(defaultValue = "") kind: String, @RequestParam(defaultValue = "") plan: String, @RequestParam(defaultValue = "") momoRef: String,
    ): String {
        val ref = momoRef.trim()
        val problem = when {
            billing.props.momoNumber.isBlank() -> "Payments aren't open yet."
            else -> problem(kind, plan, billing.subscription(seller.businessId))
                ?: if (!refPattern.matches(ref)) "Enter the MoMo transaction ID from your payment SMS (letters and numbers only)." else null
                ?: if (repo.pendingCount(seller.businessId) >= MAX_PENDING) "You already have payments waiting to be checked. We'll confirm them soon." else null
                ?: limited(seller)
        }
        if (problem != null) {
            flash.addFlashAttribute("error", problem)
            return "redirect:/console/billing"
        }
        val chosen = if (kind == "PLAN") PlanCode.of(plan) else null
        val amount = if (kind == "PLAN") billing.plans.of(chosen!!).priceMinor else billing.props.topUpPriceMinor
        try {
            repo.claim(seller.businessId, kind, chosen, amount, ref, if (kind == "TOPUP") billing.props.topUpReplies else null, billing.now(), "seller:${seller.userId}")
        } catch (e: DuplicatePaymentRefException) {
            flash.addFlashAttribute("error", e.message)
            return "redirect:/console/billing"
        }
        flash.addFlashAttribute("notice", "Thanks! We'll check your payment and confirm it, usually within a few hours.")
        return "redirect:/console/billing"
    }

    /** The plan to pay for next (STARTER, BUSINESS, PRO), or NONE: don't renew. Nothing changes until a payment. */
    @PostMapping("/next")
    fun next(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes, @RequestParam(defaultValue = "") plan: String): String {
        val code = PlanCode.of(plan)?.takeIf { it.payable || it == PlanCode.NONE }
        if (code == null) {
            flash.addFlashAttribute("error", "Choose a plan.")
        } else {
            repo.setNextPlan(seller.businessId, code, billing.now(), "seller:${seller.userId}")
            flash.addFlashAttribute("notice", if (code == PlanCode.NONE) "Your plan won't renew. The assistant stops when this period ends." else "Saved. ${billing.plans.of(code).label} is your next plan.")
        }
        return "redirect:/console/billing"
    }

    /** The seller's switches. Voice can't be turned on when the plan has no voice. */
    @PostMapping("/features")
    fun features(
        @AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes,
        @RequestParam(defaultValue = "false") voiceNotes: Boolean, @RequestParam(defaultValue = "false") photos: Boolean,
    ): String {
        val current = shops.rules(seller.businessId)
        val voiceOn = if (billing.planHasVoice(seller.businessId)) voiceNotes else current.voiceNotes
        admin.saveRules(seller.businessId, current.copy(voiceNotes = voiceOn, photos = photos))
        flash.addFlashAttribute("notice", "Saved.")
        return "redirect:/console/billing"
    }

    /** Dev only (BILLING_TEST_TOOLS): end the current period now. */
    @PostMapping("/test/end")
    fun testEnd(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes): String {
        if (!billing.props.testTools) return "redirect:/console/billing"
        jobs.endPeriodNow(seller.businessId, seller.userId)
        flash.addFlashAttribute("notice", "Test: the current period has ended.")
        return "redirect:/console/billing"
    }

    /** Dev only (BILLING_TEST_TOOLS): count [count] AI replies now. */
    @PostMapping("/test/use")
    fun testUse(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes, @RequestParam(defaultValue = "50") count: Int): String {
        if (!billing.props.testTools) return "redirect:/console/billing"
        jobs.useReplies(seller.businessId, count, seller.userId)
        flash.addFlashAttribute("notice", "Test: $count AI replies counted.")
        return "redirect:/console/billing"
    }

    /** Why this purchase can't go ahead, or null. */
    private fun problem(kind: String, plan: String, sub: Subscription): String? = when {
        kind != "PLAN" && kind != "TOPUP" -> "Choose a plan or a top-up."
        kind == "PLAN" && PlanCode.of(plan)?.payable != true -> "Choose a plan."
        kind == "TOPUP" && (!sub.active || sub.onTrial) -> "A top-up needs a paid plan. Choose a plan first."
        else -> null
    }

    private fun limited(seller: SellerPrincipal): String? =
        if (limiter.tryAcquire("pay:${seller.businessId}", billing.props.claimsPerHour, Duration.ofHours(1))) null
        else "Too many payment attempts. Please try again in an hour."

    private companion object {
        val refPattern = Regex("[A-Za-z0-9.\\-]{4,40}")
        const val MAX_PENDING = 3
    }
}
