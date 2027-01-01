package com.orderassistant.billing

import com.orderassistant.security.PlatformDb
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Service
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** What confirming or rejecting a claim did. */
enum class PaymentOutcome { CONFIRMED, REJECTED, NOT_PENDING }

/**
 * P9.5a/f cross-shop billing work, on the platform role (allowed in `PlatformAccessTest`): the operator's list,
 * confirm and reject of sellers' MoMo claims; the dev-only fake checkout and test tools; every change to a shop's
 * periods. Nothing here moves money. Logs carry ids only. A shop's lapse needs no job: its state is worked out from
 * its periods whenever it's read.
 */
@Service
@Profile("!eval")
class BillingJobs(
    private val jdbc: JdbcClient, private val platform: PlatformDb, private val plans: Plans,
    private val props: BillingProperties, private val clock: BillingClock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Claims waiting for the operator, oldest first, with the shop's name. */
    @PreAuthorize("hasAuthority('OPERATOR')")
    fun pending(): List<PaymentClaim> = platform.run {
        jdbc.sql(
            """
            SELECT p.*, b.name AS shop_name FROM billing_payment p JOIN business b ON b.id = p.business_id
            WHERE p.status = 'PENDING' ORDER BY p.created_at
            """.trimIndent(),
        ).query { rs, _ -> BillingSql.claimOf(rs, withShop = true) }.list()
    }

    /** Confirms a PENDING claim and applies it ([Billing.planChange], or a top-up). A double click confirms once. */
    @PreAuthorize("hasAuthority('OPERATOR')")
    fun confirm(paymentId: UUID, operatorId: UUID, at: Instant? = null): PaymentOutcome = platform.run {
        // No default reading `clock`: Kotlin would read it on the security proxy, where fields are null.
        val now = at ?: clock.now()
        val claim = lockPending(paymentId) ?: return@run PaymentOutcome.NOT_PENDING
        val applied = applyPayment(claim, now)
        settle(paymentId, "CONFIRMED", "operator:$operatorId", now, applied)
        log.info("Billing: payment {} ({}) confirmed as {} for business {} by operator {}", paymentId, claim.kind, applied, claim.businessId, operatorId)
        PaymentOutcome.CONFIRMED
    }

    @PreAuthorize("hasAuthority('OPERATOR')")
    fun reject(paymentId: UUID, operatorId: UUID, at: Instant? = null): PaymentOutcome = platform.run {
        // No default reading `clock`: Kotlin would read it on the security proxy, where fields are null.
        val now = at ?: clock.now()
        val claim = lockPending(paymentId) ?: return@run PaymentOutcome.NOT_PENDING
        settle(paymentId, "REJECTED", "operator:$operatorId", now, null)
        BillingSql.event(jdbc, claim.businessId, "REJECTED", "payment $paymentId", "operator:$operatorId", now)
        log.info("Billing: payment {} rejected for business {} by operator {}", paymentId, claim.businessId, operatorId)
        PaymentOutcome.REJECTED
    }

    /**
     * P9.5f, dev only ([BillingProperties.fakeCheckout]): the checkout page's "Pay" pretends the payment went through.
     * A CONFIRMED payment marked TEST-… is stored and applied exactly as an operator's confirm would. No money moves.
     */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    fun fakeCheckout(businessId: UUID, kind: String, plan: PlanCode?, sellerId: UUID): AppliedAs {
        check(props.fakeCheckout) { "The test checkout is off (BILLING_FAKE_CHECKOUT)" }
        val now = clock.now()
        return platform.run {
            val id = UUID.randomUUID()
            val amount = if (kind == "PLAN") plans.of(plan!!).priceMinor else props.topUpPriceMinor
            val replies = if (kind == "TOPUP") props.topUpReplies else null
            jdbc.sql(
                "INSERT INTO billing_payment (id, business_id, kind, plan, amount_minor, momo_ref, replies, created_at) VALUES (:id, :b, :k, :p, :a, :r, :n, :now)",
            ).param("id", id).param("b", businessId).param("k", kind).param("p", plan?.name).param("a", amount)
                .param("r", "TEST-" + id.toString().take(8).uppercase()).param("n", replies).param("now", Timestamp.from(now)).update()
            val claim = lockPending(id)!!
            val applied = applyPayment(claim, now)
            settle(id, "CONFIRMED", "test-checkout:$sellerId", now, applied)
            log.info("Billing: test checkout {} ({}) applied as {} for business {}", id, kind, applied, businessId)
            applied
        }
    }

    /** P9.5f, dev only ([BillingProperties.testTools]): ends the current period now, so the shop lapses (or a queued period starts). */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    fun endPeriodNow(businessId: UUID, sellerId: UUID) {
        check(props.testTools) { "Billing test tools are off (BILLING_TEST_TOOLS)" }
        val now = clock.now()
        platform.run {
            lockBusiness(businessId)
            val queued = jdbc.sql("SELECT id, starts_at, ends_at FROM subscription_period WHERE business_id = :b AND starts_at > :now ORDER BY starts_at")
                .param("b", businessId).param("now", Timestamp.from(now))
                .query { rs, _ -> Triple(rs.getObject("id", UUID::class.java), rs.getTimestamp("starts_at").toInstant(), rs.getTimestamp("ends_at").toInstant()) }.list()
            jdbc.sql("DELETE FROM subscription_period WHERE business_id = :b AND starts_at = :now")
                .param("b", businessId).param("now", Timestamp.from(now)).update()
            jdbc.sql("UPDATE subscription_period SET ends_at = :now WHERE business_id = :b AND starts_at < :now AND ends_at > :now")
                .param("b", businessId).param("now", Timestamp.from(now)).update()
            // A queued period (renewal or downgrade) starts now instead of later; the rest follow it.
            var next = now
            queued.forEach { (id, start, end) ->
                val length = java.time.Duration.between(start, end)
                jdbc.sql("UPDATE subscription_period SET starts_at = :s, ends_at = :e WHERE id = :id")
                    .param("s", Timestamp.from(next)).param("e", Timestamp.from(next.plus(length))).param("id", id).update()
                next = next.plus(length)
            }
            BillingSql.event(jdbc, businessId, "TEST_PERIOD_ENDED", null, "test-tools:$sellerId", now)
        }
    }

    /** P9.5f, dev only: records [count] AI replies now, as if customers had been answered. */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    fun useReplies(businessId: UUID, count: Int, sellerId: UUID) {
        check(props.testTools) { "Billing test tools are off (BILLING_TEST_TOOLS)" }
        val now = clock.now()
        platform.run {
            jdbc.sql("INSERT INTO usage_event (id, business_id, kind, created_at) SELECT gen_random_uuid(), :b, 'REPLY', :now FROM generate_series(1, :n)")
                .param("b", businessId).param("now", Timestamp.from(now)).param("n", count.coerceIn(1, 10_000)).update()
            BillingSql.event(jdbc, businessId, "TEST_REPLIES_USED", count.toString(), "test-tools:$sellerId", now)
        }
    }

    /** Applies a locked, pending claim to the shop's periods (or top-ups). Runs inside the platform transaction. */
    private fun applyPayment(claim: PaymentClaim, now: Instant): AppliedAs {
        lockBusiness(claim.businessId)
        if (claim.kind == "TOPUP") {
            jdbc.sql("UPDATE billing_payment SET replies = coalesce(replies, :n) WHERE id = :id").param("n", props.topUpReplies).param("id", claim.id).update()
            BillingSql.event(jdbc, claim.businessId, "TOPUP", "payment ${claim.id}", "system", now)
            return AppliedAs.TOPUP
        }
        val snap = BillingSql.snapshot(jdbc, claim.businessId, now)
        val change = Billing.planChange(snap.periods, plans.of(claim.plan!!), now)
        BillingSql.apply(jdbc, claim.businessId, change, claim.id)
        // The seller's "next plan" was the plan they meant to pay for; once paid, renewals follow the paid plan.
        jdbc.sql("UPDATE business SET next_plan = NULL WHERE id = :b AND next_plan IS DISTINCT FROM 'NONE'").param("b", claim.businessId).update()
        BillingSql.event(jdbc, claim.businessId, change.appliedAs.name, "${claim.plan.name} from ${change.insert.startsAt} payment ${claim.id}", "system", now)
        return change.appliedAs
    }

    private fun lockBusiness(businessId: UUID) {
        jdbc.sql("SELECT id FROM business WHERE id = :b FOR UPDATE").param("b", businessId).query(UUID::class.java).single()
    }

    private fun lockPending(paymentId: UUID): PaymentClaim? =
        jdbc.sql("SELECT * FROM billing_payment WHERE id = :id AND status = 'PENDING' FOR UPDATE")
            .param("id", paymentId).query { rs, _ -> BillingSql.claimOf(rs) }.optional().orElse(null)

    private fun settle(paymentId: UUID, status: String, by: String, now: Instant, applied: AppliedAs?) {
        jdbc.sql("UPDATE billing_payment SET status = :s, confirmed_at = :now, confirmed_by = :by, applied_as = :a WHERE id = :id")
            .param("s", status).param("now", Timestamp.from(now)).param("by", by).param("a", applied?.name).param("id", paymentId).update()
    }
}
