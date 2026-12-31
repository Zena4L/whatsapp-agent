package com.orderassistant.orders

import org.springframework.context.annotation.Profile
import com.orderassistant.shop.PAYMENT_RECEIVED
import com.orderassistant.sql.instant
import com.orderassistant.sql.uuid
import com.orderassistant.sql.likePrefix
import com.orderassistant.sql.likeContains
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** The seller's order tabs and the statuses each one holds. */
enum class OrderTab(val key: String, val label: String, val statuses: List<String>) {
    PENDING("pending", "Awaiting confirmation", listOf("PENDING_CONFIRMATION")),
    CONFIRMED("confirmed", "Confirmed", listOf("CONFIRMED", "PAID", "PART_PAID")),
    OUT("out", "Out for delivery", listOf("OUT_FOR_DELIVERY")),
    DELIVERED("delivered", "Delivered", listOf("DELIVERED")),
    CANCELLED("cancelled", "Cancelled", listOf("CANCELLED"));

    companion object {
        fun of(key: String?): OrderTab = entries.firstOrNull { it.key == key } ?: CONFIRMED
    }
}

data class OrderFilter(
    val tab: OrderTab, val from: Instant? = null, val to: Instant? = null, val region: String? = null,
    val byBus: Boolean? = null, val query: String? = null,
)

data class OrderRow(
    val id: UUID, val customerId: UUID, val customer: String, val items: String, val totalMinor: Long, val paidMinor: Long,
    val status: String, val createdAt: Instant, val changedAt: Instant, val region: String?, val byBus: Boolean, val testCustomer: Boolean,
)

data class OrderDetail(
    val id: UUID, val customerId: UUID, val customer: String, val phone: String?, val status: String, val createdAt: Instant,
    val deliveryLocation: String?, val deliveryRegion: String?, val deliveryTimeText: String?,
    val deliveryFeeMinor: Long, val byBus: Boolean, val totalMinor: Long, val paidMinor: Long,
    val lastInboundAt: Instant?,
)

data class OrderEventRow(val from: String?, val to: String, val actor: String, val reason: String?, val seller: String?, val at: Instant)
data class PaymentRow(val provider: String, val amountMinor: Long, val status: String, val method: String?, val note: String?, val at: Instant)

/** Phase I.5: the seller's orders. Reads only; changes go through OrderService, which writes the order events. */
@Repository
@Profile("!eval")
@Transactional(readOnly = true)
class OrdersRepository(private val jdbc: JdbcClient) {

    @PreAuthorize(CAN_READ)
    fun list(businessId: UUID, f: OrderFilter, limit: Int = 200): List<OrderRow> {
        val sql = StringBuilder(
            """
            SELECT o.id, o.customer_id, coalesce(c.display_name, c.phone, c.wa_user_id) AS who, o.total_minor, o.status, o.created_at,
                   o.updated_at, o.delivery_region, o.delivery_by_bus, c.is_test,
                   (SELECT coalesce(sum(p.amount_minor), 0) FROM payment p WHERE p.order_id = o.id AND p.status IN (:received)) AS paid,
                   (SELECT string_agg(i.qty || ' × ' || p.name || coalesce(' ' || nullif(array_to_string(v.option_values, ' '), ''), ''), ', ' ORDER BY p.name)
                    FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id WHERE i.order_id = o.id) AS items
            FROM customer_order o JOIN customer c ON c.id = o.customer_id
            WHERE o.business_id = :b AND o.status IN (:statuses) AND NOT c.is_test
            """.trimIndent(),
        )
        if (f.from != null) sql.append(" AND o.created_at >= :from")
        if (f.to != null) sql.append(" AND o.created_at < :to")
        if (!f.region.isNullOrBlank()) sql.append(" AND o.delivery_region = :region")
        if (f.byBus != null) sql.append(" AND o.delivery_by_bus = :bus")
        if (!f.query.isNullOrBlank()) sql.append(" AND (c.display_name ILIKE :q ESCAPE '\\' OR c.phone ILIKE :q ESCAPE '\\' OR c.wa_user_id ILIKE :q ESCAPE '\\' OR o.id::text ILIKE :qid ESCAPE '\\')")
        // Oldest first where the seller has work to do; newest first in the finished tabs.
        sql.append(if (f.tab == OrderTab.CONFIRMED || f.tab == OrderTab.OUT) " ORDER BY o.updated_at ASC" else " ORDER BY o.created_at DESC")
        sql.append(" LIMIT :n")
        var spec = jdbc.sql(sql.toString()).param("b", businessId).param("statuses", f.tab.statuses).param("n", limit).param("received", PAYMENT_RECEIVED)
        f.from?.let { spec = spec.param("from", Timestamp.from(it)) }
        f.to?.let { spec = spec.param("to", Timestamp.from(it)) }
        if (!f.region.isNullOrBlank()) spec = spec.param("region", f.region)
        f.byBus?.let { spec = spec.param("bus", it) }
        if (!f.query.isNullOrBlank()) spec = spec.param("q", likeContains(f.query)).param("qid", likePrefix(f.query.trim().removePrefix("#").lowercase()))
        return spec.query { rs, _ ->
            OrderRow(rs.uuid("id"), rs.uuid("customer_id"), rs.getString("who"), rs.getString("items") ?: "", rs.getLong("total_minor"),
                rs.getLong("paid"), rs.getString("status"), rs.instant("created_at")!!, rs.instant("updated_at")!!,
                rs.getString("delivery_region"), rs.getBoolean("delivery_by_bus"), rs.getBoolean("is_test"))
        }.list()
    }

    /** How many orders each tab holds (no other filter), for the tab labels. */
    @PreAuthorize(CAN_READ)
    fun tabCounts(businessId: UUID): Map<OrderTab, Long> {
        val byStatus = jdbc.sql(
            "SELECT o.status, count(*) AS n FROM customer_order o JOIN customer c ON c.id = o.customer_id WHERE o.business_id = :b AND NOT c.is_test GROUP BY o.status",
        ).param("b", businessId).query { rs, _ -> rs.getString("status") to rs.getLong("n") }.list().toMap()
        return OrderTab.entries.associateWith { tab -> tab.statuses.sumOf { byStatus[it] ?: 0 } }
    }

    @PreAuthorize(CAN_READ)
    fun regions(businessId: UUID): List<String> =
        jdbc.sql(
            "SELECT DISTINCT o.delivery_region FROM customer_order o JOIN customer c ON c.id = o.customer_id " +
                "WHERE o.business_id = :b AND o.delivery_region IS NOT NULL AND NOT c.is_test ORDER BY 1",
        )
            .param("b", businessId).query(String::class.java).list().filterNotNull()

    @PreAuthorize(CAN_READ)
    fun detail(businessId: UUID, orderId: UUID): OrderDetail? = jdbc.sql(
        """
        SELECT o.id, o.customer_id, coalesce(c.display_name, c.phone, c.wa_user_id) AS who, c.phone, o.status, o.created_at,
               o.delivery_location, o.delivery_region, o.delivery_time_text, o.delivery_fee_minor, o.delivery_by_bus, o.total_minor,
               (SELECT coalesce(sum(p.amount_minor), 0) FROM payment p WHERE p.order_id = o.id AND p.status IN (:received)) AS paid,
               (SELECT max(m.sent_at) FROM message_log m WHERE m.business_id = o.business_id AND m.customer_id = o.customer_id AND m.direction = 'IN') AS last_in
        FROM customer_order o JOIN customer c ON c.id = o.customer_id
        WHERE o.business_id = :b AND o.id = :o AND NOT c.is_test
        """.trimIndent(),
    ).param("b", businessId).param("o", orderId).param("received", PAYMENT_RECEIVED).query { rs, _ ->
        OrderDetail(rs.uuid("id"), rs.uuid("customer_id"), rs.getString("who"), rs.getString("phone"), rs.getString("status"),
            rs.instant("created_at")!!, rs.getString("delivery_location"), rs.getString("delivery_region"),
            rs.getString("delivery_time_text"), rs.getLong("delivery_fee_minor"), rs.getBoolean("delivery_by_bus"),
            rs.getLong("total_minor"), rs.getLong("paid"), rs.instant("last_in"))
    }.optional().orElse(null)

    @PreAuthorize(CAN_READ)
    fun events(businessId: UUID, orderId: UUID): List<OrderEventRow> = jdbc.sql(
        """
        SELECT e.from_status, e.to_status, e.actor, e.reason, s.display_name, e.created_at
        FROM order_event e LEFT JOIN seller_user s ON s.id = e.seller_user_id
        WHERE e.business_id = :b AND e.order_id = :o ORDER BY e.created_at, e.id
        """.trimIndent(),
    ).param("b", businessId).param("o", orderId).query { rs, _ ->
        OrderEventRow(rs.getString("from_status"), rs.getString("to_status"), rs.getString("actor"), rs.getString("reason"),
            rs.getString("display_name"), rs.instant("created_at")!!)
    }.list()

    @PreAuthorize(CAN_READ)
    fun payments(businessId: UUID, orderId: UUID): List<PaymentRow> = jdbc.sql(
        """
        SELECT provider, amount_minor, status, raw->>'method' AS method, raw->>'note' AS note, created_at
        FROM payment WHERE business_id = :b AND order_id = :o ORDER BY created_at
        """.trimIndent(),
    ).param("b", businessId).param("o", orderId).query { rs, _ ->
        PaymentRow(rs.getString("provider"), rs.getLong("amount_minor"), rs.getString("status"), rs.getString("method"),
            rs.getString("note"), rs.instant("created_at")!!)
    }.list()

    companion object {
        const val CAN_READ = "hasAuthority('INSIGHTS_VIEW') and @tenant.owns(#businessId)"
    }
}


