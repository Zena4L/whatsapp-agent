package com.orderassistant.insights

import com.orderassistant.shop.PAYMENT_RECEIVED

import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Headline numbers for one period (Phase I metric definitions, PLAN.md Decision Log). */
data class Kpis(
    val contacted: Long,
    val newContacted: Long,
    val confirmedOrders: Long,
    val keptOrders: Long,
    val revenueMinor: Long,
    val confirmedCustomers: Long,
    val repeatCustomers: Long,
    val handoffs: Long,
    val replyMedianSeconds: Double?,
    val replyP90Seconds: Double?,
) {
    val returning: Long get() = contacted - newContacted
    val conversionPercent: Double get() = if (contacted == 0L) 0.0 else confirmedCustomers * 100.0 / contacted
    val averageOrderMinor: Long get() = if (keptOrders == 0L) 0 else revenueMinor / keptOrders
}

data class DayCount(val day: LocalDate, val people: Long, val orders: Long)
data class Funnel(val contacted: Long, val interested: Long, val started: Long, val priced: Long, val confirmed: Long)
data class ProductStat(val code: String, val name: String, val askedBy: Long, val orderedQty: Long, val revenueMinor: Long)
data class RegionStat(val region: String, val byBus: Boolean, val orders: Long)

/** What the seller should look at now (not tied to the period). */
data class Attention(
    val openHandoffs: Long,
    val latestHandoffCustomer: String?,
    val latestHandoffReason: String?,
    val latestHandoffAt: Instant?,
    val pausedChats: Long,
    val stalePrices: Long,
    val stalePricesMinor: Long,
    val toSend: Long,
    val oldestToSendAt: Instant?,
    val soldOutAskers: Long,
    val topSoldOut: String?,
)

data class DemandRow(val detail: String, val people: Long, val lastAsked: Instant)
data class CountRow(val label: String, val count: Long)
data class SummarySettings(val enabled: Boolean, val hour: Int, val sentOn: LocalDate?, val phone: String?)
data class StaleCart(
    val orderId: UUID, val customerId: UUID, val customer: String, val items: String, val totalMinor: Long,
    val createdAt: Instant, val lastInboundAt: Instant?, val followedUpAt: Instant? = null,
)

/**
 * Phase I.2: read-only aggregates for the Overview, Insights page and daily summary. Plain SQL in the tenant
 * transaction, so Row-Level Security keeps every query inside the shop; the business id filter is kept too.
 * Test-chat customers are always left out.
 */
@Repository
@Profile("!eval")
@Transactional(readOnly = true)
class InsightsRepository(private val jdbc: JdbcClient) {

    @PreAuthorize(CAN_READ)
    fun kpis(businessId: UUID, period: Period): Kpis {
        val p = Params(businessId, period)
        val contacted = p.bind(jdbc.sql(
            """
            SELECT count(DISTINCT m.customer_id) FROM message_log m $REAL_CUSTOMER
            WHERE m.business_id = :b AND m.direction = 'IN' AND m.sent_at >= :s AND m.sent_at < :e
            """.trimIndent(),
        )).query(Long::class.java).single()
        val newContacted = p.bind(jdbc.sql(
            """
            SELECT count(*) FROM (
              SELECT m.customer_id, min(m.sent_at) AS first FROM message_log m $REAL_CUSTOMER
              WHERE m.business_id = :b AND m.direction = 'IN' GROUP BY m.customer_id
            ) f WHERE f.first >= :s AND f.first < :e
            """.trimIndent(),
        )).query(Long::class.java).single()
        data class Orders(val confirmed: Long, val kept: Long, val revenue: Long, val customers: Long, val repeat: Long)
        val orders = p.bind(jdbc.sql(
            """
            WITH confirmed AS (
              SELECT DISTINCT ON (o.id) o.id, o.customer_id, o.status, o.total_minor
              FROM order_event e JOIN customer_order o ON o.id = e.order_id JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
              WHERE e.business_id = :b AND e.to_status = 'CONFIRMED' AND e.created_at >= :s AND e.created_at < :e
            )
            SELECT count(*) AS confirmed,
                   count(*) FILTER (WHERE status <> 'CANCELLED') AS kept,
                   coalesce(sum(total_minor) FILTER (WHERE status <> 'CANCELLED'), 0) AS revenue,
                   count(DISTINCT customer_id) AS customers,
                   count(DISTINCT customer_id) FILTER (WHERE EXISTS (
                     SELECT 1 FROM order_event e2 JOIN customer_order o2 ON o2.id = e2.order_id
                     WHERE o2.customer_id = confirmed.customer_id AND e2.business_id = :b AND e2.to_status = 'CONFIRMED' AND e2.created_at < :s
                   )) AS repeat
            FROM confirmed
            """.trimIndent(),
        )).query { rs, _ -> Orders(rs.getLong("confirmed"), rs.getLong("kept"), rs.getLong("revenue"), rs.getLong("customers"), rs.getLong("repeat")) }.single()
        val handoffs = p.bind(jdbc.sql(
            """
            SELECT count(*) FROM handoff h JOIN customer c ON c.id = h.customer_id AND NOT c.is_test
            WHERE h.business_id = :b AND h.created_at >= :s AND h.created_at < :e
            """.trimIndent(),
        )).query(Long::class.java).single()
        val reply = p.bind(jdbc.sql(
            """
            SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY d) AS median, percentile_cont(0.9) WITHIN GROUP (ORDER BY d) AS p90
            FROM (
              SELECT extract(EPOCH FROM (
                SELECT min(o.sent_at) FROM message_log o
                WHERE o.business_id = m.business_id AND o.customer_id = m.customer_id AND o.direction = 'OUT'
                  AND o.sent_at >= m.sent_at
              ) - m.sent_at) AS d
              FROM message_log m $REAL_CUSTOMER
              WHERE m.business_id = :b AND m.direction = 'IN' AND m.sent_at >= :s AND m.sent_at < :e
            ) x WHERE d IS NOT NULL
            """.trimIndent(),
        )).query { rs, _ -> rs.getObject("median")?.let { (it as Number).toDouble() } to rs.getObject("p90")?.let { (it as Number).toDouble() } }.single()
        return Kpis(contacted, newContacted, orders.confirmed, orders.kept, orders.revenue, orders.customers, orders.repeat, handoffs, reply.first, reply.second)
    }

    /** People who messaged and orders confirmed, per day of the period (days with nothing included). */
    @PreAuthorize(CAN_READ)
    fun daily(businessId: UUID, period: Period): List<DayCount> {
        val p = Params(businessId, period)
        val people = p.bind(jdbc.sql(
            """
            SELECT (m.sent_at AT TIME ZONE :tz)::date AS day, count(DISTINCT m.customer_id) AS n
            FROM message_log m $REAL_CUSTOMER
            WHERE m.business_id = :b AND m.direction = 'IN' AND m.sent_at >= :s AND m.sent_at < :e GROUP BY 1
            """.trimIndent(),
        )).query { rs, _ -> rs.getDate("day").toLocalDate() to rs.getLong("n") }.list().toMap()
        val orders = p.bind(jdbc.sql(
            """
            SELECT (e.created_at AT TIME ZONE :tz)::date AS day, count(DISTINCT e.order_id) AS n
            FROM order_event e JOIN customer_order o ON o.id = e.order_id JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
            WHERE e.business_id = :b AND e.to_status = 'CONFIRMED' AND e.created_at >= :s AND e.created_at < :e GROUP BY 1
            """.trimIndent(),
        )).query { rs, _ -> rs.getDate("day").toLocalDate() to rs.getLong("n") }.list().toMap()
        return period.dates().map { DayCount(it, people[it] ?: 0, orders[it] ?: 0) }
    }

    /**
     * Cumulative funnel over the people who messaged in the period: each stage counts everyone who got at least
     * that far (someone who confirmed also counts as priced, started and interested).
     */
    @PreAuthorize(CAN_READ)
    fun funnel(businessId: UUID, period: Period): Funnel = Params(businessId, period).bind(jdbc.sql(
        """
        WITH contacted AS (
          SELECT DISTINCT m.customer_id FROM message_log m $REAL_CUSTOMER
          WHERE m.business_id = :b AND m.direction = 'IN' AND m.sent_at >= :s AND m.sent_at < :e
        ), t AS (
          SELECT customer_id, bool_or(intent = 'ASK_QUESTION') AS asked,
                 bool_or(intent IN ('PLACE_ORDER', 'CHANGE_ORDER') OR route IN ('PROPOSE_ORDER', 'CONFIRM_ORDER', 'CHANGE_ORDER')) AS started
          FROM conversation_turn WHERE business_id = :b AND created_at >= :s AND created_at < :e GROUP BY customer_id
        ), priced AS (
          SELECT DISTINCT o.customer_id FROM order_event e JOIN customer_order o ON o.id = e.order_id
          WHERE e.business_id = :b AND e.to_status = 'PENDING_CONFIRMATION' AND e.created_at >= :s AND e.created_at < :e
        ), confirmed AS (
          SELECT DISTINCT o.customer_id FROM order_event e JOIN customer_order o ON o.id = e.order_id
          WHERE e.business_id = :b AND e.to_status = 'CONFIRMED' AND e.created_at >= :s AND e.created_at < :e
        )
        SELECT count(*) AS contacted,
               count(*) FILTER (WHERE t.asked OR t.started OR p.customer_id IS NOT NULL OR k.customer_id IS NOT NULL) AS interested,
               count(*) FILTER (WHERE t.started OR p.customer_id IS NOT NULL OR k.customer_id IS NOT NULL) AS started,
               count(*) FILTER (WHERE p.customer_id IS NOT NULL OR k.customer_id IS NOT NULL) AS priced,
               count(*) FILTER (WHERE k.customer_id IS NOT NULL) AS confirmed
        FROM contacted c LEFT JOIN t ON t.customer_id = c.customer_id
          LEFT JOIN priced p ON p.customer_id = c.customer_id LEFT JOIN confirmed k ON k.customer_id = c.customer_id
        """.trimIndent(),
    )).query { rs, _ -> Funnel(rs.getLong("contacted"), rs.getLong("interested"), rs.getLong("started"), rs.getLong("priced"), rs.getLong("confirmed")) }.single()

    /** Turns per intent (button taps have none and are left out). */
    @PreAuthorize(CAN_READ)
    fun intents(businessId: UUID, period: Period): Map<String, Long> = Params(businessId, period).bind(jdbc.sql(
        """
        SELECT t.intent, count(*) AS n FROM conversation_turn t $REAL_TURN_CUSTOMER
        WHERE t.business_id = :b AND t.intent IS NOT NULL AND t.created_at >= :s AND t.created_at < :e GROUP BY t.intent
        """.trimIndent(),
    )).query { rs, _ -> rs.getString("intent") to rs.getLong("n") }.list().toMap()

    /** Inbound messages per modality (TEXT, VOICE_NOTE, AUDIO, INTERACTIVE, LOCATION, ...). */
    @PreAuthorize(CAN_READ)
    fun modalities(businessId: UUID, period: Period): Map<String, Long> = Params(businessId, period).bind(jdbc.sql(
        """
        SELECT m.modality, count(*) AS n FROM message_log m $REAL_CUSTOMER
        WHERE m.business_id = :b AND m.direction = 'IN' AND m.sent_at >= :s AND m.sent_at < :e GROUP BY m.modality
        """.trimIndent(),
    )).query { rs, _ -> rs.getString("modality") to rs.getLong("n") }.list().toMap()

    /** Inbound messages by weekday (1 = Monday) and two-hour block (0..11), in the shop's time zone. */
    @PreAuthorize(CAN_READ)
    fun busyHours(businessId: UUID, period: Period): List<List<Long>> {
        val grid = List(7) { LongArray(12) }
        Params(businessId, period).bind(jdbc.sql(
            """
            SELECT extract(ISODOW FROM m.sent_at AT TIME ZONE :tz)::int AS dow,
                   (extract(HOUR FROM m.sent_at AT TIME ZONE :tz)::int / 2) AS block, count(*) AS n
            FROM message_log m $REAL_CUSTOMER
            WHERE m.business_id = :b AND m.direction = 'IN' AND m.sent_at >= :s AND m.sent_at < :e GROUP BY 1, 2
            """.trimIndent(),
        )).query { rs, _ -> grid[rs.getInt("dow") - 1][rs.getInt("block")] = rs.getLong("n") }.list()
        return grid.map { it.toList() }
    }

    /** Products people asked about (from turns) next to what they ordered (confirmed, not cancelled). */
    @PreAuthorize(CAN_READ)
    fun topProducts(businessId: UUID, period: Period, limit: Int = 6): List<ProductStat> {
        val p = Params(businessId, period)
        val asked = p.bind(jdbc.sql(
            """
            SELECT item->>'code' AS code, count(DISTINCT t.customer_id) AS n
            FROM conversation_turn t $REAL_TURN_CUSTOMER, jsonb_array_elements(t.products) AS item
            WHERE t.business_id = :b AND t.created_at >= :s AND t.created_at < :e AND item->>'code' IS NOT NULL GROUP BY 1
            """.trimIndent(),
        )).query { rs, _ -> rs.getString("code") to rs.getLong("n") }.list().toMap()
        val ordered = p.bind(jdbc.sql(
            """
            WITH confirmed AS (
              SELECT DISTINCT e.order_id FROM order_event e JOIN customer_order o ON o.id = e.order_id
                JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
              WHERE e.business_id = :b AND e.to_status = 'CONFIRMED' AND e.created_at >= :s AND e.created_at < :e AND o.status <> 'CANCELLED'
            )
            SELECT pr.code, sum(i.qty) AS qty, sum(i.qty * i.unit_price_minor) AS revenue
            FROM confirmed k JOIN order_item i ON i.order_id = k.order_id JOIN variant v ON v.id = i.variant_id JOIN product pr ON pr.id = v.product_id
            GROUP BY pr.code
            """.trimIndent(),
        )).query { rs, _ -> rs.getString("code") to (rs.getLong("qty") to rs.getLong("revenue")) }.list().toMap()
        val names = jdbc.sql("SELECT code, name FROM product WHERE business_id = :b").param("b", businessId)
            .query { rs, _ -> rs.getString("code") to rs.getString("name") }.list().toMap()
        return (asked.keys + ordered.keys).filter { it in names }.map {
            ProductStat(it, names.getValue(it), asked[it] ?: 0, ordered[it]?.first ?: 0, ordered[it]?.second ?: 0)
        }.sortedWith(compareByDescending<ProductStat> { it.revenueMinor }.thenByDescending { it.askedBy }).take(limit)
    }

    /** Confirmed, not cancelled orders per region, split into the shop's own areas and by bus. */
    @PreAuthorize(CAN_READ)
    fun regions(businessId: UUID, period: Period): List<RegionStat> = Params(businessId, period).bind(jdbc.sql(
        """
        SELECT coalesce(o.delivery_region, 'Not known') AS region, o.delivery_by_bus AS bus, count(DISTINCT o.id) AS n
        FROM order_event e JOIN customer_order o ON o.id = e.order_id JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
        WHERE e.business_id = :b AND e.to_status = 'CONFIRMED' AND e.created_at >= :s AND e.created_at < :e AND o.status <> 'CANCELLED'
        GROUP BY 1, 2 ORDER BY 3 DESC
        """.trimIndent(),
    )).query { rs, _ -> RegionStat(rs.getString("region"), rs.getBoolean("bus"), rs.getLong("n")) }.list()

    @PreAuthorize(CAN_READ)
    fun attention(businessId: UUID, staleAfter: Duration, now: Instant = Instant.now()): Attention {
        data class H(val count: Long, val who: String?, val reason: String?, val at: Instant?)
        val handoff = jdbc.sql(
            """
            SELECT (SELECT count(*) FROM handoff h JOIN customer c ON c.id = h.customer_id AND NOT c.is_test
                    WHERE h.business_id = :b AND h.resolved_at IS NULL) AS n,
                   l.who, l.reason, l.created_at
            FROM (SELECT 1) one LEFT JOIN LATERAL (
              SELECT coalesce(c.display_name, c.phone, 'A customer') AS who, h.reason, h.created_at
              FROM handoff h JOIN customer c ON c.id = h.customer_id AND NOT c.is_test
              WHERE h.business_id = :b AND h.resolved_at IS NULL ORDER BY h.created_at DESC LIMIT 1
            ) l ON TRUE
            """.trimIndent(),
        ).param("b", businessId)
            .query { rs, _ -> H(rs.getLong("n"), rs.getString("who"), rs.getString("reason"), rs.getTimestamp("created_at")?.toInstant()) }.single()
        val paused = jdbc.sql("SELECT count(*) FROM customer WHERE business_id = :b AND NOT is_test AND bot_paused_until > :now")
            .param("b", businessId).param("now", Timestamp.from(now)).query(Long::class.java).single()
        val stale = jdbc.sql(
            """
            SELECT count(*) AS n, coalesce(sum(o.total_minor), 0) AS total
            FROM customer_order o JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
            WHERE o.business_id = :b AND o.status = 'PENDING_CONFIRMATION' AND o.created_at < :cut AND o.created_at > :since
            """.trimIndent(),
        ).param("b", businessId).param("cut", Timestamp.from(now.minus(staleAfter))).param("since", Timestamp.from(now.minus(Duration.ofDays(30))))
            .query { rs, _ -> rs.getLong("n") to rs.getLong("total") }.single()
        val toSend = jdbc.sql(
            """
            SELECT count(*) AS n, min(o.updated_at) AS oldest
            FROM customer_order o JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
            WHERE o.business_id = :b AND o.status IN ('CONFIRMED', 'PAID', 'PART_PAID')
            """.trimIndent(),
        ).param("b", businessId).query { rs, _ -> rs.getLong("n") to rs.getTimestamp("oldest")?.toInstant() }.single()
        val soldOut = jdbc.sql(
            """
            SELECT count(DISTINCT t.customer_id) AS n,
                   (SELECT t2.missing_detail FROM conversation_turn t2 JOIN customer c2 ON c2.id = t2.customer_id AND NOT c2.is_test
                    WHERE t2.business_id = :b AND t2.missing_kind = 'STOCK' AND t2.created_at > :since
                    GROUP BY t2.missing_detail ORDER BY count(DISTINCT t2.customer_id) DESC LIMIT 1) AS top
            FROM conversation_turn t $REAL_TURN_CUSTOMER
            WHERE t.business_id = :b AND t.missing_kind = 'STOCK' AND t.created_at > :since
            """.trimIndent(),
        ).param("b", businessId).param("since", Timestamp.from(now.minus(Duration.ofDays(7))))
            .query { rs, _ -> rs.getLong("n") to rs.getString("top") }.single()
        return Attention(handoff.count, handoff.who, handoff.reason, handoff.at, paused, stale.first, stale.second,
            toSend.first, toSend.second, soldOut.first, soldOut.second)
    }

    /** Turns where the bot asked again for [kind] (STOCK, PRODUCT, NOT_SERVED), grouped by what was asked for (ignoring case; the latest spelling is shown). */
    @PreAuthorize(CAN_READ)
    fun lostDemand(businessId: UUID, period: Period, kind: String, limit: Int = 20): List<DemandRow> = Params(businessId, period).bind(jdbc.sql(
        """
        SELECT (array_agg(trim(t.missing_detail) ORDER BY t.created_at DESC))[1] AS detail, count(DISTINCT t.customer_id) AS people,
               max(t.created_at) AS last
        FROM conversation_turn t $REAL_TURN_CUSTOMER
        WHERE t.business_id = :b AND t.missing_kind = :kind AND t.missing_detail IS NOT NULL AND trim(t.missing_detail) <> ''
          AND t.created_at >= :s AND t.created_at < :e
        GROUP BY lower(trim(t.missing_detail)) ORDER BY 2 DESC, 3 DESC LIMIT :n
        """.trimIndent(),
    )).param("kind", kind).param("n", limit)
        .query { rs, _ -> DemandRow(rs.getString("detail"), rs.getLong("people"), rs.getTimestamp("last").toInstant()) }.list()

    @PreAuthorize(CAN_READ)
    fun handoffReasons(businessId: UUID, period: Period): List<CountRow> = Params(businessId, period).bind(jdbc.sql(
        """
        SELECT h.reason, count(*) AS n FROM handoff h JOIN customer c ON c.id = h.customer_id AND NOT c.is_test
        WHERE h.business_id = :b AND h.created_at >= :s AND h.created_at < :e GROUP BY h.reason ORDER BY 2 DESC LIMIT 10
        """.trimIndent(),
    )).query { rs, _ -> CountRow(rs.getString("reason"), rs.getLong("n")) }.list()

    /** Prices sent more than [staleAfter] ago and still waiting for the customer (last 30 days). */
    @PreAuthorize(CAN_READ)
    fun staleCarts(businessId: UUID, staleAfter: Duration, now: Instant = Instant.now(), limit: Int = 30): List<StaleCart> = jdbc.sql(
        """
        SELECT o.id, o.customer_id, coalesce(c.display_name, c.phone, 'Customer') AS who, o.total_minor, o.created_at,
               (SELECT string_agg(i.qty || ' × ' || p.name || coalesce(' ' || nullif(array_to_string(v.option_values, ' '), ''), ''), ', ' ORDER BY p.name)
                FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id WHERE i.order_id = o.id) AS items,
               (SELECT max(m.sent_at) FROM message_log m WHERE m.business_id = o.business_id AND m.customer_id = o.customer_id AND m.direction = 'IN') AS last_in,
               (SELECT max(m.sent_at) FROM message_log m WHERE m.business_id = o.business_id AND m.order_id = o.id AND m.sent_by = 'SYSTEM') AS followed
        FROM customer_order o JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
        WHERE o.business_id = :b AND o.status = 'PENDING_CONFIRMATION' AND o.created_at < :cut AND o.created_at > :since
        ORDER BY o.created_at DESC LIMIT :n
        """.trimIndent(),
    ).param("b", businessId).param("cut", Timestamp.from(now.minus(staleAfter))).param("since", Timestamp.from(now.minus(Duration.ofDays(30))))
        .param("n", limit)
        .query { rs, _ ->
            StaleCart(rs.getObject("id", UUID::class.java), rs.getObject("customer_id", UUID::class.java), rs.getString("who"),
                rs.getString("items") ?: "", rs.getLong("total_minor"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("last_in")?.toInstant(), rs.getTimestamp("followed")?.toInstant())
        }.list()

    /** Price of each product by code, to estimate sold-out demand. */
    @PreAuthorize(CAN_READ)
    fun productPrices(businessId: UUID): Map<String, Pair<String, Long>> =
        jdbc.sql("SELECT code, name, price_minor FROM product WHERE business_id = :b").param("b", businessId)
            .query { rs, _ -> rs.getString("code").lowercase() to (rs.getString("name") to rs.getLong("price_minor")) }.list().toMap()

    /** The first day a turn was recorded: intent-based insights start there (V8). */
    @PreAuthorize(CAN_READ)
    fun firstTurnAt(businessId: UUID): Instant? =
        jdbc.sql("SELECT min(created_at) FROM conversation_turn WHERE business_id = :b").param("b", businessId)
            .query { rs, _ -> rs.getTimestamp(1)?.toInstant() }.list().firstOrNull()

    /** Chats waiting for the seller: an open hand-off, or a chat the seller took over. */
    @PreAuthorize(CAN_READ)
    fun needsReplyCount(businessId: UUID, now: Instant = Instant.now()): Long = jdbc.sql(
        """
        SELECT count(*) FROM customer c
        WHERE c.business_id = :b AND NOT c.is_test
          AND (c.bot_paused_until > :now OR EXISTS (SELECT 1 FROM handoff h WHERE h.customer_id = c.id AND h.resolved_at IS NULL))
        """.trimIndent(),
    ).param("b", businessId).param("now", Timestamp.from(now)).query(Long::class.java).single()

    /** Confirmed orders not fully paid yet (count, amount still owed), from recorded payments. */
    @PreAuthorize(CAN_READ)
    fun unpaid(businessId: UUID): Pair<Long, Long> = jdbc.sql(
        """
        SELECT count(*) AS n, coalesce(sum(o.total_minor - o.paid), 0) AS owed FROM (
          SELECT o.total_minor, (SELECT coalesce(sum(p.amount_minor), 0) FROM payment p WHERE p.order_id = o.id AND p.status IN (:received)) AS paid
          FROM customer_order o JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
          WHERE o.business_id = :b AND o.status IN ('CONFIRMED', 'PART_PAID', 'OUT_FOR_DELIVERY', 'DELIVERED')
        ) o WHERE o.paid < o.total_minor
        """.trimIndent(),
    ).param("b", businessId).param("received", PAYMENT_RECEIVED).query { rs, _ -> rs.getLong("n") to rs.getLong("owed") }.single()

    /** The daily-summary settings, for the Overview card. */
    @PreAuthorize(CAN_READ)
    fun summarySettings(businessId: UUID): SummarySettings = jdbc.sql(
        "SELECT summary_enabled, summary_hour, summary_sent_on, handoff_phone FROM business WHERE id = :b",
    ).param("b", businessId).query { rs, _ ->
        SummarySettings(rs.getBoolean("summary_enabled"), rs.getInt("summary_hour"), rs.getDate("summary_sent_on")?.toLocalDate(), rs.getString("handoff_phone"))
    }.single()

    /** The shop's time zone, for whole days in its own clock. */
    @PreAuthorize(CAN_READ)
    fun timeZone(businessId: UUID): java.time.ZoneId =
        Period.zoneOf(jdbc.sql("SELECT time_zone FROM business WHERE id = :b").param("b", businessId).query(String::class.java).optional().orElse(null))

    /** Revenue per day of the period (confirmed, not cancelled), for the revenue sparkline. */
    @PreAuthorize(CAN_READ)
    fun dailyRevenue(businessId: UUID, period: Period): List<Long> {
        val byDay = Params(businessId, period).bind(jdbc.sql(
            """
            SELECT (k.at AT TIME ZONE :tz)::date AS day, sum(o.total_minor) AS revenue
            FROM (SELECT e.order_id, min(e.created_at) AS at FROM order_event e
                  WHERE e.business_id = :b AND e.to_status = 'CONFIRMED' AND e.created_at >= :s AND e.created_at < :e GROUP BY e.order_id) k
              JOIN customer_order o ON o.id = k.order_id JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
            WHERE o.status <> 'CANCELLED' GROUP BY 1
            """.trimIndent(),
        )).query { rs, _ -> rs.getDate("day").toLocalDate() to rs.getLong("revenue") }.list().toMap()
        return period.dates().map { byDay[it] ?: 0 }
    }

    private class Params(val businessId: UUID, val period: Period) {
        fun bind(spec: JdbcClient.StatementSpec): JdbcClient.StatementSpec =
            spec.param("b", businessId).param("s", Timestamp.from(period.start)).param("e", Timestamp.from(period.end))
                .param("tz", period.zone.id)
    }

    companion object {
        /** Sellers read their shop's insights; the daily-summary job (system identity) reads them too. */
        const val CAN_READ = "hasAnyAuthority('INSIGHTS_VIEW', 'ROLE_SYSTEM') and @tenant.owns(#businessId)"
        private const val REAL_CUSTOMER = "JOIN customer c ON c.id = m.customer_id AND NOT c.is_test"
        private const val REAL_TURN_CUSTOMER = "JOIN customer c ON c.id = t.customer_id AND NOT c.is_test"
    }
}
