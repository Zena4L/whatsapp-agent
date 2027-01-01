package com.orderassistant.billing

import com.orderassistant.shop.ShopRules
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.floor

/** One subscription period as stored (P9.5f), with the REPLY usage counted in it. */
data class Period(
    val id: UUID,
    val plan: PlanCode,
    val startsAt: Instant,
    val endsAt: Instant,
    /** The plan's replies when the period was created. */
    val replies: Int,
    /** REPLY usage from its start until the next period starts (a period lapsed into grace keeps counting). */
    val used: Long = 0,
)

/** A confirmed top-up: when, and how many replies it added. */
data class TopUp(val at: Instant, val replies: Int)

/**
 * The shop's plan right now, worked out from its periods by [Billing.stateOf]. When no period covers now, [plan] and
 * [periodEndsAt] are the last period's (so a lapsed trial still reads "trial"), and [Billing.active] is false unless
 * a payment is being checked ([grace]).
 */
data class BillingState(
    val plan: PlanCode,
    val planStartedAt: Instant,
    val periodEndsAt: Instant,
    /** Unused top-up replies available in this period. */
    val extraReplies: Int,
    /** REPLY usage events in this period. */
    val usedReplies: Long,
    /** This period's own replies. */
    val replies: Int = 0,
    /** The period ended, a payment claim is still pending, and the grace days aren't over. */
    val grace: Boolean = false,
    /** The plan the seller means to pay for next; NONE = don't renew; null = not chosen (renew the current plan). */
    val nextPlan: PlanCode? = null,
    /** Paid periods that start later (a renewal or a downgrade), in order. */
    val upcoming: List<Period> = emptyList(),
    /** When the oldest pending claim was made, or null. */
    val pendingSince: Instant? = null,
)

/** One kind of usage recorded for an answered customer message. Only REPLY counts against the allowance. */
enum class UsageKind { REPLY, VOICE, PHOTO }

/** A console notice about the plan; [level] drives its look (the UI session styles it). */
data class BillingNotice(val level: Level, val text: String) {
    enum class Level { INFO, WARNING, STOPPED }
}

/** The numbers the Plan page shows, all computed in code from the database. */
data class Meter(
    val plan: Plan,
    val used: Long,
    /** Period replies plus unused top-ups (the grace margin is not shown). */
    val allowance: Long,
    val periodEndsAt: Instant,
    val daysLeft: Long,
    val active: Boolean,
    val canReply: Boolean,
    val grace: Boolean = false,
) {
    /** 0–100, for a progress bar. */
    val percent: Int get() = if (allowance <= 0) 100 else ((used * 100) / allowance).coerceIn(0, 100).toInt()
    val left: Long get() = (allowance - used).coerceAtLeast(0)
}

/** What a confirmed plan payment does to the shop's periods. */
enum class AppliedAs { START, RENEW, UPGRADE, DOWNGRADE, TOPUP }

/** A period to insert. */
data class NewPeriod(val plan: PlanCode, val startsAt: Instant, val endsAt: Instant, val replies: Int)

/** The period changes for one plan payment: cut the current one short, move queued ones, insert the new one. */
data class PlanChange(
    val appliedAs: AppliedAs,
    val insert: NewPeriod,
    /** Period id → its new end (the current period, cut at now). Deleted instead when that leaves nothing. */
    val truncate: Pair<UUID, Instant>? = null,
    /** Queued periods moved to follow the new one: id → (start, end). */
    val shift: List<Triple<UUID, Instant, Instant>> = emptyList(),
)

/**
 * P9.5a/f: the billing rules, as pure code. An "AI reply" is one real customer message the assistant answered (text,
 * voice or photo); seller replies, test chat and the daily summary never count.
 */
object Billing {

    /** The period's replies plus unused top-ups. */
    fun allowance(plan: Plan, state: BillingState): Long =
        if (state.plan == PlanCode.NONE) 0 else state.replies.toLong() + state.extraReplies

    /** Inside a period, or waiting on a payment check after one. */
    fun active(state: BillingState, now: Instant): Boolean =
        state.plan != PlanCode.NONE && (now.isBefore(state.periodEndsAt) || state.grace)

    /** The allowance plus the [grace] margin, rounded down. */
    fun hardLimit(plan: Plan, state: BillingState, grace: Double): Long = floor(allowance(plan, state) * (1 + grace)).toLong()

    /** May the assistant answer one more customer message? */
    fun canReply(plan: Plan, state: BillingState, now: Instant, grace: Double): Boolean =
        active(state, now) && state.usedReplies < hardLimit(plan, state, grace)

    /** Voice notes are listened to only when the plan has voice, the seller's switch is on and voice is on globally. */
    fun voiceAllowed(plan: Plan, rules: ShopRules, globallyEnabled: Boolean): Boolean = plan.voice && rules.voiceNotes && globallyEnabled

    /**
     * The shop's state at [now] from its [periods], confirmed [topUps], the oldest pending claim and the chosen next plan.
     * Top-ups count from the start of the current unbroken run of periods; replies used beyond a past period's own
     * allowance in that run came out of them.
     */
    fun stateOf(
        periods: List<Period>, topUps: List<TopUp>, pendingSince: Instant?, nextPlan: PlanCode?, now: Instant, graceDays: Long,
    ): BillingState {
        val sorted = periods.sortedBy { it.startsAt }
        val current = sorted.lastOrNull { !it.startsAt.isAfter(now) && now.isBefore(it.endsAt) }
        val upcoming = sorted.filter { it.startsAt.isAfter(now) }
        val base = current ?: sorted.lastOrNull { !it.endsAt.isAfter(now) }
            ?: return BillingState(PlanCode.NONE, now, now, 0, 0, nextPlan = nextPlan, upcoming = upcoming, pendingSince = pendingSince)
        val grace = current == null && pendingSince != null && now.isBefore(base.endsAt.plus(Duration.ofDays(graceDays)))
        val run = ArrayDeque(listOf(base))
        var i = sorted.indexOf(base) - 1
        while (i >= 0 && !sorted[i].endsAt.isBefore(run.first().startsAt)) { run.addFirst(sorted[i]); i-- }
        val topped = topUps.filter { !it.at.isBefore(run.first().startsAt) }.sumOf { it.replies.toLong() }
        val overage = run.toList().dropLast(1).sumOf { (it.used - it.replies).coerceAtLeast(0) }
        return BillingState(
            plan = base.plan, planStartedAt = base.startsAt, periodEndsAt = base.endsAt,
            extraReplies = (topped - overage).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), usedReplies = base.used,
            replies = base.replies, grace = grace, nextPlan = nextPlan, upcoming = upcoming, pendingSince = pendingSince,
        )
    }

    /**
     * What paying for [plan] at [now] does: no plan or a trial → it starts now (a trial's days don't carry over); the
     * same plan → a renewal queued after the last period; a higher plan → an upgrade now, with queued periods moved to
     * follow it; a lower plan → a downgrade queued after the last period.
     */
    fun planChange(periods: List<Period>, plan: Plan, now: Instant): PlanChange {
        val sorted = periods.sortedBy { it.startsAt }
        val current = sorted.lastOrNull { !it.startsAt.isAfter(now) && now.isBefore(it.endsAt) }
        val upcoming = sorted.filter { it.startsAt.isAfter(now) }
        val length = Duration.ofDays(plan.days.toLong())
        fun startNow(kind: AppliedAs): PlanChange {
            val end = now.plus(length)
            var next = end
            val shifted = upcoming.map { p ->
                val d = Duration.between(p.startsAt, p.endsAt)
                Triple(p.id, next, next.plus(d)).also { next = next.plus(d) }
            }
            return PlanChange(kind, NewPeriod(plan.code, now, end, plan.replies), current?.let { it.id to now }, shifted)
        }
        val chainEnd = (listOfNotNull(current) + upcoming).maxOfOrNull { it.endsAt } ?: now
        return when {
            current == null -> startNow(AppliedAs.START)
            current.plan == PlanCode.TRIAL -> startNow(AppliedAs.START)
            plan.code == current.plan -> PlanChange(AppliedAs.RENEW, NewPeriod(plan.code, chainEnd, chainEnd.plus(length), plan.replies))
            plan.rank > current.plan.ordinal -> startNow(AppliedAs.UPGRADE)
            else -> PlanChange(AppliedAs.DOWNGRADE, NewPeriod(plan.code, chainEnd, chainEnd.plus(length), plan.replies))
        }
    }

    fun meter(plan: Plan, state: BillingState, now: Instant, grace: Double): Meter = Meter(
        plan = plan, used = state.usedReplies, allowance = allowance(plan, state), periodEndsAt = state.periodEndsAt,
        daysLeft = Duration.between(now, state.periodEndsAt).toDays().coerceAtLeast(0), active = active(state, now),
        canReply = canReply(plan, state, now, grace), grace = state.grace,
    )

    /**
     * The warning for the console and the daily summary, or null: payment being checked, stopped (period over or
     * allowance used up), 100%, 80% ([BillingProperties.warnAt]), or the period ending within
     * [BillingProperties.renewalNoticeDays] with nothing paid after it.
     */
    fun notice(plan: Plan, state: BillingState, now: Instant, props: BillingProperties): BillingNotice? {
        val m = meter(plan, state, now, props.grace)
        val trial = state.plan == PlanCode.TRIAL
        val renewed = state.upcoming.isNotEmpty()
        return when {
            state.grace ->
                BillingNotice(BillingNotice.Level.WARNING, "Your plan has ended and we're checking your payment. The assistant keeps answering until ${day(state.periodEndsAt.plus(Duration.ofDays(props.graceDays)))}.")
            state.plan == PlanCode.NONE || !m.active ->
                BillingNotice(BillingNotice.Level.STOPPED, if (trial) "Your free trial has ended. Choose a plan so the assistant keeps answering customers." else "Your plan has ended. Renew it so the assistant keeps answering customers.")
            !m.canReply ->
                BillingNotice(BillingNotice.Level.STOPPED, "You've used all your AI replies. Customers are told you'll reply yourself. Add a top-up or change plan.")
            m.allowance > 0 && m.used >= m.allowance ->
                BillingNotice(BillingNotice.Level.WARNING, "You've used all ${m.allowance} AI replies for this period. A few more are allowed, then customers are told you'll reply yourself.")
            m.allowance > 0 && m.used >= floor(m.allowance * props.warnAt).toLong() ->
                BillingNotice(BillingNotice.Level.WARNING, "You've used ${m.used} of ${m.allowance} AI replies (${m.percent}%).")
            !renewed && state.nextPlan != PlanCode.NONE && Duration.between(now, state.periodEndsAt) <= Duration.ofDays(props.renewalNoticeDays) ->
                BillingNotice(BillingNotice.Level.INFO, (if (trial) "Your free trial ends" else "Your plan ends") + " in ${daysText(now, state.periodEndsAt)}.")
            else -> null
        }
    }

    private fun daysText(now: Instant, end: Instant): String {
        val hours = Duration.between(now, end).toHours()
        return when {
            hours < 24 -> "less than a day"
            hours < 48 -> "1 day"
            else -> "${hours / 24} days"
        }
    }

    /** "Sat 16 Jan", in Ghana time. */
    fun day(at: Instant): String =
        java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.UK).format(at.atZone(java.time.ZoneId.of("Africa/Accra")))
}

/** A seller's payment claim, as the Plan page and the operator list show it. */
data class PaymentClaim(
    val id: UUID,
    val businessId: UUID,
    val kind: String,
    val plan: PlanCode?,
    val amountMinor: Long,
    val momoRef: String,
    val status: String,
    val createdAt: Instant,
    val confirmedAt: Instant?,
    /** Filled only in the operator list. */
    val shopName: String? = null,
    /** What confirming it did (START, RENEW, UPGRADE, DOWNGRADE, TOPUP). */
    val appliedAs: String? = null,
)

/** One line of the shop's billing history. */
data class BillingEvent(val kind: String, val detail: String?, val actor: String, val at: Instant)
