package com.orderassistant.billing

import org.springframework.boot.context.properties.ConfigurationProperties

/** The plans a shop can be on (P9.5a). NONE: the trial or period ended and nothing was paid. */
enum class PlanCode { TRIAL, STARTER, BUSINESS, PRO, NONE;
    /** Plans a seller can pay for. */
    val payable: Boolean get() = this == STARTER || this == BUSINESS || this == PRO

    companion object {
        fun of(name: String?): PlanCode? = entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }
    }
}

/** One plan as configured in `app.billing.plans`. [priceMinor] 0 for the trial. */
data class Plan(
    val code: PlanCode,
    val label: String,
    val priceMinor: Long,
    /** AI replies included per period. */
    val replies: Int,
    /** Whether customers' voice notes are listened to on this plan. */
    val voice: Boolean,
    /** How long one period lasts. */
    val days: Int,
    /** Assistant turns per hour for the whole shop (P9.5f): a runaway chat can't burn the month's replies in minutes. */
    val turnsPerHour: Int = 60,
) {
    /** Order of the paid plans, for "upgrade now, downgrade at the end". */
    val rank: Int get() = code.ordinal
}

/** One plan's settings in application.yml. */
data class PlanSpec(
    val label: String = "",
    val priceMinor: Long = 0,
    val replies: Int = 0,
    val voice: Boolean = false,
    val days: Int = 30,
    val turnsPerHour: Int = 60,
)

/** P9.5a billing settings (`app.billing`). Prices and allowances are config, never code. */
@ConfigurationProperties("app.billing")
data class BillingProperties(
    val plans: Map<PlanCode, PlanSpec> = emptyMap(),
    val currency: String = "GHS",
    /** A top-up: its price and the AI replies it adds, kept while a plan is active. */
    val topUpPriceMinor: Long = 5000,
    val topUpReplies: Int = 300,
    /** Share of the allowance allowed over it, so a busy afternoon isn't cut off mid-conversation. */
    val grace: Double = 0.05,
    /** Share of the allowance at which the seller is warned. */
    val warnAt: Double = 0.8,
    /** The renewal notice shows this many days before the period ends. */
    val renewalNoticeDays: Long = 3,
    /** The platform's MoMo number sellers pay to (pilot: manual payments). Blank hides the pay form. */
    val momoNumber: String = "",
    /** Emails that get the OPERATOR authority at login. */
    val operatorEmails: List<String> = emptyList(),
    /** P9.5f: after a period ends with a payment still being checked, the assistant keeps answering this long. */
    val graceDays: Long = 3,
    /** P9.5f: "I've paid" and test checkouts per shop per hour. */
    val claimsPerHour: Int = 5,
    /**
     * P9.5f, dev only: the checkout page pretends the payment went through and starts the plan. No money moves.
     * Refused under the `cloud` profile.
     */
    val fakeCheckout: Boolean = false,
    /** P9.5f, dev only: test buttons on the Plan page (end the period now, use replies). Refused under `cloud`. */
    val testTools: Boolean = false,
    /** P9.5f, dev only: moves billing's clock forward (e.g. P15D) to try renewals and lapses. Refused under `cloud`. */
    val clockOffset: java.time.Duration = java.time.Duration.ZERO,
)

/** The configured plans, looked up by code. Missing plans fall back to a zero-reply plan without voice. */
class Plans(private val props: BillingProperties) {
    fun of(code: PlanCode): Plan = props.plans[code].let { s ->
        Plan(code, s?.label?.ifBlank { null } ?: code.name.lowercase().replaceFirstChar(Char::uppercase),
            s?.priceMinor ?: 0, if (code == PlanCode.NONE) 0 else s?.replies ?: 0, code != PlanCode.NONE && s?.voice == true, s?.days ?: 30,
            s?.turnsPerHour ?: 60)
    }

    /** The plans a seller can buy, cheapest first. */
    fun payable(): List<Plan> = PlanCode.entries.filter { it.payable }.map(::of).sortedBy { it.priceMinor }

    val trialDays: Int get() = of(PlanCode.TRIAL).days
}
