package com.orderassistant.billing

import com.orderassistant.shop.MessageKey
import com.orderassistant.shop.Messages
import com.orderassistant.shop.ShopRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** P9.5a: the billing rules, as pure code. */
class BillingTest {
    private val props = BillingProperties(
        plans = mapOf(
            PlanCode.TRIAL to PlanSpec("Free trial", 0, 100, true, 14),
            PlanCode.STARTER to PlanSpec("Starter", 9900, 600, false, 30),
            PlanCode.BUSINESS to PlanSpec("Business", 24900, 2000, true, 30),
            PlanCode.PRO to PlanSpec("Pro", 79900, 6000, true, 30),
        ),
    )
    private val plans = Plans(props)
    private val now = Instant.parse("2027-01-10T12:00:00Z")

    private fun state(plan: PlanCode = PlanCode.STARTER, used: Long = 0, extra: Int = 0, endsIn: Duration = Duration.ofDays(20)) =
        BillingState(plan, now.minus(Duration.ofDays(10)), now.plus(endsIn), extra, used, replies = plans.of(plan).replies)

    private val days = Duration.ofDays(1)
    private fun period(plan: PlanCode, startDaysAgo: Long, lengthDays: Long, used: Long = 0) = Period(
        java.util.UUID.randomUUID(), plan, now.minus(days.multipliedBy(startDaysAgo)),
        now.minus(days.multipliedBy(startDaysAgo)).plus(days.multipliedBy(lengthDays)), plans.of(plan).replies, used,
    )

    private fun can(s: BillingState) = Billing.canReply(plans.of(s.plan), s, now, props.grace)

    @Test
    fun `allowance is the plan's replies plus unused top-ups`() {
        assertEquals(600, Billing.allowance(plans.of(PlanCode.STARTER), state()))
        assertEquals(900, Billing.allowance(plans.of(PlanCode.STARTER), state(extra = 300)))
        assertEquals(0, Billing.allowance(plans.of(PlanCode.NONE), state(plan = PlanCode.NONE)))
    }

    @Test
    fun `a 5 percent grace margin is allowed over the allowance`() {
        assertTrue(can(state(used = 600)), "at 100% the grace still answers")
        assertTrue(can(state(used = 629)))
        assertFalse(can(state(used = 630)), "600 + 5% = 630")
        assertTrue(can(state(used = 900, extra = 300)), "top-ups raise the limit")
        assertFalse(can(state(used = 945, extra = 300)))
    }

    @Test
    fun `a lapsed trial or period, or no plan, stops the assistant`() {
        assertFalse(can(state(plan = PlanCode.TRIAL, endsIn = Duration.ofMinutes(-1))))
        assertFalse(can(state(endsIn = Duration.ZERO)))
        assertFalse(can(state(plan = PlanCode.NONE)))
        assertTrue(can(state(plan = PlanCode.TRIAL, used = 99)))
    }

    @Test
    fun `voice needs a plan with voice, the seller's switch and the global switch`() {
        val on = ShopRules()
        val off = ShopRules(voiceNotes = false)
        assertTrue(Billing.voiceAllowed(plans.of(PlanCode.TRIAL), on, true))
        assertFalse(Billing.voiceAllowed(plans.of(PlanCode.STARTER), on, true), "Starter has no voice")
        assertTrue(Billing.voiceAllowed(plans.of(PlanCode.BUSINESS), on, true))
        assertFalse(Billing.voiceAllowed(plans.of(PlanCode.BUSINESS), off, true), "the seller switched it off")
        assertFalse(Billing.voiceAllowed(plans.of(PlanCode.PRO), on, false), "VOICE_ENABLED=false")
        assertFalse(Billing.voiceAllowed(plans.of(PlanCode.NONE), on, true))
    }

    @Test
    fun `notices at 80 and 100 percent, near the end, and when stopped`() {
        assertNull(Billing.notice(plans.of(PlanCode.STARTER), state(used = 100), now, props))
        assertEquals(BillingNotice.Level.WARNING, Billing.notice(plans.of(PlanCode.STARTER), state(used = 480), now, props)!!.level)
        assertTrue(Billing.notice(plans.of(PlanCode.STARTER), state(used = 480), now, props)!!.text.contains("480 of 600"))
        assertTrue(Billing.notice(plans.of(PlanCode.STARTER), state(used = 600), now, props)!!.text.contains("used all 600"))
        assertEquals(BillingNotice.Level.STOPPED, Billing.notice(plans.of(PlanCode.STARTER), state(used = 630), now, props)!!.level)
        val ending = Billing.notice(plans.of(PlanCode.TRIAL), state(plan = PlanCode.TRIAL, endsIn = Duration.ofHours(60)), now, props)!!
        assertEquals(BillingNotice.Level.INFO, ending.level)
        assertEquals("Your free trial ends in 2 days.", ending.text)
        assertTrue(Billing.notice(plans.of(PlanCode.TRIAL), state(plan = PlanCode.TRIAL, endsIn = Duration.ofHours(-1)), now, props)!!.text.contains("trial has ended"))
    }

    @Test
    fun `the state is the period covering now, with queued periods as upcoming`() {
        val current = period(PlanCode.BUSINESS, 10, 30, used = 40)
        val queued = period(PlanCode.BUSINESS, -20, 30)
        val s = Billing.stateOf(listOf(queued, current), emptyList(), null, null, now, 3)
        assertEquals(PlanCode.BUSINESS, s.plan)
        assertEquals(current.endsAt, s.periodEndsAt)
        assertEquals(40, s.usedReplies)
        assertEquals(2000, s.replies)
        assertEquals(listOf(queued), s.upcoming)
        assertTrue(Billing.active(s, now))
    }

    @Test
    fun `with no period covering now, the last one's plan, stopped unless a claim is pending within the grace days`() {
        val ended = period(PlanCode.STARTER, 32, 30)
        val lapsed = Billing.stateOf(listOf(ended), emptyList(), null, null, now, 3)
        assertEquals(PlanCode.STARTER, lapsed.plan)
        assertFalse(Billing.active(lapsed, now))
        val pending = Billing.stateOf(listOf(ended), emptyList(), now.minus(days), null, now, 3)
        assertTrue(pending.grace, "ended 2 days ago, claim pending, 3 grace days")
        assertTrue(Billing.active(pending, now))
        assertEquals(BillingNotice.Level.WARNING, Billing.notice(plans.of(PlanCode.STARTER), pending, now, props)!!.level)
        val late = Billing.stateOf(listOf(period(PlanCode.STARTER, 34, 30)), emptyList(), now.minus(days), null, now, 3)
        assertFalse(late.grace, "ended 4 days ago: grace is over")
        assertEquals(PlanCode.NONE, Billing.stateOf(emptyList(), emptyList(), null, null, now, 3).plan)
    }

    @Test
    fun `top-ups last through an unbroken run of periods, less what earlier periods used past their own replies`() {
        val first = period(PlanCode.STARTER, 40, 30, used = 700)
        val second = period(PlanCode.STARTER, 10, 30, used = 5)
        val topUp = TopUp(now.minus(days.multipliedBy(35)), 300)
        assertEquals(200, Billing.stateOf(listOf(first, second), listOf(topUp), null, null, now, 3).extraReplies, "100 of 300 used in the first period")
        val gap = period(PlanCode.STARTER, 5, 30)
        assertEquals(0, Billing.stateOf(listOf(first, gap), listOf(topUp), null, null, now, 3).extraReplies, "a break in the plan drops top-ups")
    }

    @Test
    fun `paying on a trial or with no plan starts the plan now and cuts the trial short`() {
        val trial = period(PlanCode.TRIAL, 3, 14)
        val change = Billing.planChange(listOf(trial), plans.of(PlanCode.BUSINESS), now)
        assertEquals(AppliedAs.START, change.appliedAs)
        assertEquals(now, change.insert.startsAt)
        assertEquals(now.plus(days.multipliedBy(30)), change.insert.endsAt)
        assertEquals(trial.id to now, change.truncate)
        assertEquals(AppliedAs.START, Billing.planChange(listOf(period(PlanCode.PRO, 40, 30)), plans.of(PlanCode.STARTER), now).appliedAs, "lapsed")
    }

    @Test
    fun `the same plan renews after the last queued period`() {
        val current = period(PlanCode.BUSINESS, 10, 30)
        val queued = period(PlanCode.BUSINESS, -20, 30)
        val change = Billing.planChange(listOf(current, queued), plans.of(PlanCode.BUSINESS), now)
        assertEquals(AppliedAs.RENEW, change.appliedAs)
        assertEquals(queued.endsAt, change.insert.startsAt)
        assertNull(change.truncate)
    }

    @Test
    fun `a higher plan starts now, with no credit, and queued periods move after it`() {
        val current = period(PlanCode.STARTER, 10, 30)
        val queued = period(PlanCode.STARTER, -20, 30)
        val change = Billing.planChange(listOf(current, queued), plans.of(PlanCode.PRO), now)
        assertEquals(AppliedAs.UPGRADE, change.appliedAs)
        assertEquals(now, change.insert.startsAt)
        assertEquals(6000, change.insert.replies)
        assertEquals(current.id to now, change.truncate)
        assertEquals(listOf(Triple(queued.id, change.insert.endsAt, change.insert.endsAt.plus(days.multipliedBy(30)))), change.shift)
    }

    @Test
    fun `a lower plan is queued after the current period`() {
        val current = period(PlanCode.PRO, 10, 30)
        val change = Billing.planChange(listOf(current), plans.of(PlanCode.STARTER), now)
        assertEquals(AppliedAs.DOWNGRADE, change.appliedAs)
        assertEquals(current.endsAt, change.insert.startsAt)
        assertNull(change.truncate)
    }

    @Test
    fun `no renewal notice once the next period is paid or the seller chose not to renew`() {
        val ending = state(endsIn = Duration.ofHours(30))
        assertEquals("Your plan ends in 1 day.", Billing.notice(plans.of(PlanCode.STARTER), ending, now, props)!!.text)
        assertNull(Billing.notice(plans.of(PlanCode.STARTER), ending.copy(upcoming = listOf(period(PlanCode.STARTER, -1, 30))), now, props))
        assertNull(Billing.notice(plans.of(PlanCode.STARTER), ending.copy(nextPlan = PlanCode.NONE), now, props))
    }

    @Test
    fun `the checkout says what paying does`() {
        val trialSub = Subscription(Billing.stateOf(listOf(period(PlanCode.TRIAL, 3, 14)), emptyList(), null, null, now, 3), listOf(period(PlanCode.TRIAL, 3, 14)), plans.of(PlanCode.TRIAL), now)
        val start = BillingPages.checkout("PLAN", plans.of(PlanCode.BUSINESS), trialSub, plans, props)
        assertEquals("Business plan", start.title)
        assertEquals(AppliedAs.START, start.appliedAs)
        assertTrue(start.whatHappens.startsWith("Business starts as soon as you pay, with 2,000 AI replies until "), start.whatHappens)
        assertTrue(start.whatHappens.endsWith("Your free trial ends then."))
        val pro = listOf(period(PlanCode.PRO, 10, 30))
        val proSub = Subscription(Billing.stateOf(pro, emptyList(), null, null, now, 3), pro, plans.of(PlanCode.PRO), now)
        assertTrue(BillingPages.checkout("PLAN", plans.of(PlanCode.STARTER), proSub, plans, props).whatHappens.contains("Voice notes stop then."))
        assertEquals("Top-up: 300 AI replies", BillingPages.checkout("TOPUP", null, proSub, plans, props).title)
        val cards = BillingPages.cards(proSub, plans, props)
        assertEquals(listOf("Switch at renewal", "Switch at renewal", "Pay for next period"), cards.map { it.action })
        assertEquals(listOf(false, false, true), cards.map { it.current })
        assertEquals(listOf("Choose Starter", "Choose Business", "Choose Pro"), BillingPages.cards(trialSub, plans, props).map { it.action })
    }

    @Test
    fun `history lines read as plain words`() {
        val rows = BillingPages.events(listOf(
            BillingEvent("TRIAL_STARTED", "next plan BUSINESS", "signup", now),
            BillingEvent("UPGRADE", "PRO from 2027-01-10T12:00:00Z payment x", "system", now),
            BillingEvent("CANCELLED", "NONE", "seller:1", now),
        ), plans)
        assertEquals(listOf("Free trial started, then Business", "Upgraded to Pro", "Set not to renew"), rows.map { it.text })
    }

    @Test
    fun `the meter shows used, allowance and days left`() {
        val m = Billing.meter(plans.of(PlanCode.BUSINESS), state(plan = PlanCode.BUSINESS, used = 500), now, props.grace)
        assertEquals(25, m.percent)
        assertEquals(1500, m.left)
        assertEquals(20, m.daysLeft)
        assertTrue(m.active && m.canReply)
    }

    @Test
    fun `payable plans are the three paid ones, cheapest first`() {
        assertEquals(listOf(PlanCode.STARTER, PlanCode.BUSINESS, PlanCode.PRO), plans.payable().map { it.code })
        assertEquals(14, plans.trialDays)
    }

    @Test
    fun `the new customer messages are valid and keep their wording`() {
        listOf(MessageKey.SELLER_WILL_REPLY, MessageKey.VOICE_OFF, MessageKey.VOICE_TOO_LONG).forEach { assertNull(Messages.problem(it, it.default), it.name) }
        assertEquals("{shop} will reply to you shortly.", MessageKey.SELLER_WILL_REPLY.default)
        assertTrue(MessageKey.SELLER_WILL_REPLY.placeholders.containsKey("shop"))
    }
}
