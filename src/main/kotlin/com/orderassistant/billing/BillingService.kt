package com.orderassistant.billing

import com.orderassistant.listening.VoiceProperties
import com.orderassistant.shop.ShopRules
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Billing's "now" (P9.5f). In dev it can run ahead ([BillingProperties.clockOffset]) to try renewals and lapses. */
class BillingClock(private val offset: Duration = Duration.ZERO) {
    fun now(): Instant = Instant.now().plus(offset)
    val shifted: Boolean get() = !offset.isZero
}

@Configuration
@Profile("!eval")
@EnableConfigurationProperties(BillingProperties::class)
class BillingConfig {
    @Bean fun plans(props: BillingProperties) = Plans(props)

    /** The dev-only switches can't be on in the hosted app: a fake payment there would be a free plan. */
    @Bean
    fun billingClock(props: BillingProperties, env: Environment): BillingClock {
        if (env.acceptsProfiles(Profiles.of("cloud"))) {
            check(!props.fakeCheckout) { "BILLING_FAKE_CHECKOUT is for local testing only and can't be on with the cloud profile" }
            check(!props.testTools) { "BILLING_TEST_TOOLS is for local testing only and can't be on with the cloud profile" }
            check(props.clockOffset.isZero) { "BILLING_CLOCK_OFFSET is for local testing only and can't be set with the cloud profile" }
        }
        return BillingClock(props.clockOffset)
    }
}

/** P9.5a/f: [Billing]'s rules applied to one shop's periods. Used by the agent, the test chat and the console. */
@Service
@Profile("!eval")
class BillingService(
    private val repo: BillingRepository,
    val plans: Plans,
    val props: BillingProperties,
    val clock: BillingClock,
    private val voice: ObjectProvider<VoiceProperties>,
) {
    fun now(): Instant = clock.now()

    fun state(businessId: UUID, now: Instant = now()): BillingState = repo.snapshot(businessId, now).let {
        Billing.stateOf(it.periods, it.topUps, it.pendingSince, it.nextPlan, now, props.graceDays)
    }

    /** Everything about the shop's subscription, read once. */
    fun subscription(businessId: UUID, now: Instant = now()): Subscription {
        val snap = repo.snapshot(businessId, now)
        val state = Billing.stateOf(snap.periods, snap.topUps, snap.pendingSince, snap.nextPlan, now, props.graceDays)
        return Subscription(state, snap.periods, effectivePlan(state, now), now)
    }

    /** The plan whose features apply now: NONE once the shop has lapsed. */
    fun effectivePlan(state: BillingState, now: Instant): Plan = if (Billing.active(state, now)) plans.of(state.plan) else plans.of(PlanCode.NONE)

    fun plan(state: BillingState): Plan = plans.of(state.plan)

    fun canReply(businessId: UUID, now: Instant = now()): Boolean =
        state(businessId, now).let { Billing.canReply(plan(it), it, now, props.grace) }

    /** Whether this shop's voice notes are listened to: plan, the seller's switch and the global switch. */
    fun voiceAllowed(businessId: UUID, rules: ShopRules): Boolean {
        val now = now()
        return Billing.voiceAllowed(effectivePlan(state(businessId, now), now), rules, voice.ifAvailable?.enabled ?: false)
    }

    /** Whether the plan has voice at all (the seller's switch is locked otherwise). */
    fun planHasVoice(businessId: UUID): Boolean = now().let { effectivePlan(state(businessId, it), it).voice }

    /** Customers' photos are matched only when the seller's switch is on (plans don't limit photos). */
    fun photosAllowed(rules: ShopRules): Boolean = rules.photos

    fun record(businessId: UUID, messageLogId: UUID, kinds: Collection<UsageKind>): Int = repo.record(businessId, messageLogId, kinds, now())

    fun meter(businessId: UUID, now: Instant = now()): Meter =
        state(businessId, now).let { Billing.meter(plan(it), it, now, props.grace) }

    fun notice(businessId: UUID, now: Instant = now()): BillingNotice? =
        state(businessId, now).let { Billing.notice(plan(it), it, now, props) }

    /**
     * For the agent, before any model call: why the assistant stopped for this shop (the handoff's reason), or null
     * while it may reply; and the shop's turns per hour on its plan.
     */
    fun gate(businessId: UUID): Gate {
        val now = now()
        val s = state(businessId, now)
        val reason = when {
            !Billing.active(s, now) -> if (s.plan == PlanCode.TRIAL) "Free trial ended" else "Plan ended"
            !Billing.canReply(plan(s), s, now, props.grace) -> "AI reply limit reached"
            else -> null
        }
        return Gate(reason, plan(s).turnsPerHour)
    }

    /** Why the assistant stopped for this shop, for the handoff row; null while it may reply. */
    fun stopReason(businessId: UUID): String? = gate(businessId).stopReason

    /** The reference a seller puts on their MoMo payment: the start of the shop's id. */
    fun reference(businessId: UUID): String = "CC-" + businessId.toString().take(8).uppercase()
}

/** The agent's billing check: [stopReason] null = may reply; [turnsPerHour] = the plan's shop-wide limit. */
data class Gate(val stopReason: String?, val turnsPerHour: Int)

/** A shop's subscription as the Plan and checkout pages use it. */
data class Subscription(val state: BillingState, val periods: List<Period>, val effective: Plan, val now: Instant) {
    val active: Boolean get() = Billing.active(state, now)
    val onTrial: Boolean get() = active && state.plan == PlanCode.TRIAL
}
