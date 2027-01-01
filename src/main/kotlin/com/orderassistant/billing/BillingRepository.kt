package com.orderassistant.billing

import org.springframework.context.annotation.Profile
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The MoMo transaction id is already on another live claim (any shop). */
class DuplicatePaymentRefException : RuntimeException("That transaction ID has already been used.")

/**
 * P9.5a/f: one shop's periods, usage, claims and history. Plain SQL, always as that shop (Row-Level Security applies);
 * cross-shop work and every change to periods is in [BillingJobs] (the shop's role can't write periods).
 */
@Repository
@Profile("!eval")
@Transactional
class BillingRepository(private val jdbc: JdbcClient) {

    /** Everything [Billing.stateOf] needs, read in one transaction. */
    @PreAuthorize("@tenant.owns(#businessId)")
    @Transactional(readOnly = true)
    fun snapshot(businessId: UUID, now: Instant): BillingSql.Snapshot = BillingSql.snapshot(jdbc, businessId, now)

    /**
     * Records [kinds] for one answered message, only when its customer is a real one (test chat never counts).
     * Idempotent: a retried turn adds nothing. Returns the rows added. [now] is billing's clock.
     */
    @PreAuthorize("@tenant.owns(#businessId)")
    fun record(businessId: UUID, messageLogId: UUID, kinds: Collection<UsageKind>, now: Instant): Int = kinds.distinct().sumOf { kind ->
        jdbc.sql(
            """
            INSERT INTO usage_event (id, business_id, message_log_id, kind, created_at)
            SELECT :id, m.business_id, m.id, :k, :now FROM message_log m JOIN customer c ON c.id = m.customer_id AND c.business_id = m.business_id
            WHERE m.id = :m AND m.business_id = :b AND NOT c.is_test
            ON CONFLICT (message_log_id, kind) DO NOTHING
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("k", kind.name).param("now", Timestamp.from(now)).param("m", messageLogId).param("b", businessId).update()
    }

    /** A seller's "I've paid": a PENDING claim. The amount comes from config (the caller), never from the form. */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    fun claim(businessId: UUID, kind: String, plan: PlanCode?, amountMinor: Long, momoRef: String, replies: Int?, now: Instant, actor: String): UUID {
        val id = UUID.randomUUID()
        try {
            jdbc.sql(
                "INSERT INTO billing_payment (id, business_id, kind, plan, amount_minor, momo_ref, replies, created_at) VALUES (:id, :b, :k, :p, :a, :r, :n, :now)",
            ).param("id", id).param("b", businessId).param("k", kind).param("p", plan?.name).param("a", amountMinor).param("r", momoRef)
                .param("n", replies).param("now", Timestamp.from(now)).update()
        } catch (e: DuplicateKeyException) {
            throw DuplicatePaymentRefException()
        }
        BillingSql.event(jdbc, businessId, "CLAIMED", "$kind ${plan?.name ?: ""} payment $id".trim(), actor, now)
        return id
    }

    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    @Transactional(readOnly = true)
    fun pendingCount(businessId: UUID): Int =
        jdbc.sql("SELECT count(*) FROM billing_payment WHERE business_id = :b AND status = 'PENDING'").param("b", businessId).query(Int::class.java).single()

    /** The shop's own claims, newest first. */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    @Transactional(readOnly = true)
    fun payments(businessId: UUID, limit: Int = 20): List<PaymentClaim> =
        jdbc.sql("SELECT * FROM billing_payment WHERE business_id = :b ORDER BY created_at DESC LIMIT :n")
            .param("b", businessId).param("n", limit).query { rs, _ -> BillingSql.claimOf(rs) }.list()

    /** The plan the seller means to pay for next; NONE = don't renew. */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    fun setNextPlan(businessId: UUID, plan: PlanCode, now: Instant, actor: String) {
        jdbc.sql("UPDATE business SET next_plan = :p WHERE id = :b").param("p", plan.name).param("b", businessId).update()
        BillingSql.event(jdbc, businessId, if (plan == PlanCode.NONE) "CANCELLED" else "NEXT_PLAN", plan.name, actor, now)
    }

    /** The shop's billing history, newest first. */
    @PreAuthorize("hasAuthority('BILLING_MANAGE') and @tenant.owns(#businessId)")
    @Transactional(readOnly = true)
    fun events(businessId: UUID, limit: Int = 30): List<BillingEvent> =
        jdbc.sql("SELECT kind, detail, actor, created_at FROM billing_event WHERE business_id = :b ORDER BY created_at DESC LIMIT :n")
            .param("b", businessId).param("n", limit)
            .query { rs, _ -> BillingEvent(rs.getString("kind"), rs.getString("detail"), rs.getString("actor"), rs.getTimestamp("created_at").toInstant()) }
            .list()
}

/** SQL shared by the shop's repository and the platform jobs; each caller brings its own transaction and role. */
object BillingSql {

    data class Snapshot(val periods: List<Period>, val topUps: List<TopUp>, val pendingSince: Instant?, val nextPlan: PlanCode?)

    /** How far back periods and top-ups are read; longer unbroken runs lose their oldest top-ups. */
    private val HISTORY: Duration = Duration.ofDays(400)

    fun snapshot(jdbc: JdbcClient, businessId: UUID, now: Instant): Snapshot {
        val since = Timestamp.from(now.minus(HISTORY))
        val periods = jdbc.sql(
            """
            SELECT p.id, p.plan, p.starts_at, p.ends_at, p.replies,
                   (SELECT count(*) FROM usage_event u WHERE u.business_id = p.business_id AND u.kind = 'REPLY' AND u.created_at >= p.starts_at
                      AND u.created_at < coalesce((SELECT min(q.starts_at) FROM subscription_period q
                                                   WHERE q.business_id = p.business_id AND q.starts_at > p.starts_at), 'infinity')) AS used
            FROM subscription_period p WHERE p.business_id = :b AND p.ends_at > :since ORDER BY p.starts_at
            """.trimIndent(),
        ).param("b", businessId).param("since", since).query { rs, _ ->
            Period(rs.getObject("id", UUID::class.java), PlanCode.valueOf(rs.getString("plan")), rs.getTimestamp("starts_at").toInstant(),
                rs.getTimestamp("ends_at").toInstant(), rs.getInt("replies"), rs.getLong("used"))
        }.list()
        val topUps = jdbc.sql("SELECT confirmed_at, coalesce(replies, 0) AS replies FROM billing_payment WHERE business_id = :b AND kind = 'TOPUP' AND status = 'CONFIRMED' AND confirmed_at > :since")
            .param("b", businessId).param("since", since).query { rs, _ -> TopUp(rs.getTimestamp("confirmed_at").toInstant(), rs.getInt("replies")) }.list()
        val pending = jdbc.sql("SELECT min(created_at) FROM billing_payment WHERE business_id = :b AND status = 'PENDING'")
            .param("b", businessId).query { rs, _ -> rs.getTimestamp(1)?.toInstant() }.list().firstOrNull()
        val next = jdbc.sql("SELECT next_plan FROM business WHERE id = :b").param("b", businessId)
            .query { rs, _ -> PlanCode.of(rs.getString(1)) }.list().firstOrNull()
        return Snapshot(periods, topUps, pending, next)
    }

    /** Applies [change] (the caller holds the business row lock and runs on the platform role). */
    fun apply(jdbc: JdbcClient, businessId: UUID, change: PlanChange, paymentId: UUID?) {
        change.truncate?.let { (id, end) ->
            val cut = jdbc.sql("UPDATE subscription_period SET ends_at = :e WHERE id = :id AND business_id = :b AND starts_at < :e")
                .param("e", Timestamp.from(end)).param("id", id).param("b", businessId).update()
            if (cut == 0) jdbc.sql("DELETE FROM subscription_period WHERE id = :id AND business_id = :b").param("id", id).param("b", businessId).update()
        }
        // Moved latest first, so a period never overlaps the one it is moving past.
        change.shift.sortedByDescending { it.second }.forEach { (id, start, end) ->
            jdbc.sql("UPDATE subscription_period SET starts_at = :s, ends_at = :e WHERE id = :id AND business_id = :b")
                .param("s", Timestamp.from(start)).param("e", Timestamp.from(end)).param("id", id).param("b", businessId).update()
        }
        insertPeriod(jdbc, businessId, change.insert, paymentId)
    }

    fun insertPeriod(jdbc: JdbcClient, businessId: UUID, p: NewPeriod, paymentId: UUID? = null): UUID {
        val id = UUID.randomUUID()
        jdbc.sql("INSERT INTO subscription_period (id, business_id, plan, starts_at, ends_at, replies, payment_id) VALUES (:id, :b, :p, :s, :e, :r, :pay)")
            .param("id", id).param("b", businessId).param("p", p.plan.name).param("s", Timestamp.from(p.startsAt)).param("e", Timestamp.from(p.endsAt))
            .param("r", p.replies).param("pay", paymentId).update()
        return id
    }

    fun event(jdbc: JdbcClient, businessId: UUID, kind: String, detail: String?, actor: String, now: Instant) {
        jdbc.sql("INSERT INTO billing_event (id, business_id, kind, detail, actor, created_at) VALUES (:id, :b, :k, :d, :a, :now)")
            .param("id", UUID.randomUUID()).param("b", businessId).param("k", kind).param("d", detail?.take(200)).param("a", actor.take(100))
            .param("now", Timestamp.from(now)).update()
    }

    fun claimOf(rs: ResultSet, withShop: Boolean = false) = PaymentClaim(
        rs.getObject("id", UUID::class.java), rs.getObject("business_id", UUID::class.java), rs.getString("kind"),
        PlanCode.of(rs.getString("plan")), rs.getLong("amount_minor"), rs.getString("momo_ref"), rs.getString("status"),
        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("confirmed_at")?.toInstant(),
        if (withShop) rs.getString("shop_name") else null, rs.getString("applied_as"),
    )
}
