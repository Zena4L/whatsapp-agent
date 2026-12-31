package com.orderassistant.exports

import com.orderassistant.shop.LineDetail
import org.springframework.context.annotation.Profile
import com.orderassistant.shop.CONFIRMED_STATUSES
import com.orderassistant.shop.PAYMENT_RECEIVED
import com.orderassistant.sql.instant
import com.orderassistant.sql.strings
import com.orderassistant.sql.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

data class CustomerExport(
    val name: String?, val phone: String?, val waUserId: String, val firstSeen: Instant, val lastAt: Instant?, val messages: Long,
    val orders: Long, val spentMinor: Long, val tags: List<String>, val notes: Long,
)

data class OrderLineExport(
    val orderId: UUID, val createdAt: Instant, val status: String, val customer: String?, val phone: String?,
    val product: String?, val options: String?, val qty: Int, val unitPriceMinor: Long,
    val deliveryFeeMinor: Long, val totalMinor: Long, val paidMinor: Long,
    val region: String?, val location: String?, val byBus: Boolean,
    /** "Message on the cake: Happy birthday Ama" (Phase C.2 custom details), null when none. */
    val details: String? = null,
)

/**
 * Phase I.8: rows for the CSV exports. Same rules as the pages: only this shop (RLS and the business id), never
 * test-chat customers. A null [from] means from the start.
 */
@Repository
@Profile("!eval")
@Transactional(readOnly = true)
class ExportsRepository(private val jdbc: JdbcClient) {

    /** Customers who wrote or were written to in the range (everyone when [from] is null). */
    @PreAuthorize(CAN_EXPORT)
    fun customers(businessId: UUID, from: Instant?, to: Instant?, limit: Int = MAX_ROWS): List<CustomerExport> {
        val range = if (from == null) "" else "AND EXISTS (SELECT 1 FROM message_log r WHERE r.business_id = c.business_id AND r.customer_id = c.id AND r.sent_at >= :from AND r.sent_at < :to)"
        var spec = jdbc.sql(
            """
            SELECT c.display_name, c.phone, c.wa_user_id, c.created_at, c.tags, m.n AS messages, m.last_at, o.n AS orders, o.spent,
                   (SELECT count(*) FROM customer_note n WHERE n.customer_id = c.id) AS notes
            FROM customer c
            LEFT JOIN LATERAL (SELECT count(*) AS n, max(sent_at) AS last_at FROM message_log WHERE business_id = c.business_id AND customer_id = c.id) m ON TRUE
            LEFT JOIN LATERAL (SELECT count(*) AS n, coalesce(sum(total_minor), 0) AS spent FROM customer_order
                               WHERE customer_id = c.id AND status IN (:confirmed)) o ON TRUE
            WHERE c.business_id = :b AND NOT c.is_test $range
            ORDER BY m.last_at DESC NULLS LAST, c.created_at DESC LIMIT :n
            """.trimIndent(),
        ).param("b", businessId).param("confirmed", CONFIRMED).param("n", limit)
        if (from != null) spec = spec.param("from", Timestamp.from(from)).param("to", Timestamp.from(to!!))
        return spec.query { rs, _ ->
            @Suppress("UNCHECKED_CAST")
            val tags = (rs.getArray("tags")?.array as? Array<String>)?.toList() ?: emptyList()
            CustomerExport(rs.getString("display_name"), rs.getString("phone"), rs.getString("wa_user_id"), rs.instant("created_at")!!,
                rs.instant("last_at"), rs.getLong("messages"), rs.getLong("orders"), rs.getLong("spent"), tags, rs.getLong("notes"))
        }.list()
    }

    /** One row per order line, for orders placed in the range, oldest first. */
    @PreAuthorize(CAN_EXPORT)
    fun orderLines(businessId: UUID, from: Instant?, to: Instant?, limit: Int = MAX_ROWS): List<OrderLineExport> {
        val range = if (from == null) "" else "AND o.created_at >= :from AND o.created_at < :to"
        var spec = jdbc.sql(
            """
            SELECT o.id, o.created_at, o.status, coalesce(c.display_name, c.phone, c.wa_user_id) AS who, c.phone,
                   p.name AS product, p.option_names, v.option_values, coalesce(i.details, '[]'::jsonb)::text AS details, coalesce(i.qty, 0) AS qty, coalesce(i.unit_price_minor, 0) AS unit,
                   o.delivery_fee_minor, o.total_minor, o.delivery_region, o.delivery_location, o.delivery_by_bus,
                   (SELECT coalesce(sum(pm.amount_minor), 0) FROM payment pm WHERE pm.order_id = o.id AND pm.status IN (:received)) AS paid
            FROM customer_order o
            JOIN customer c ON c.id = o.customer_id AND NOT c.is_test
            LEFT JOIN order_item i ON i.order_id = o.id
            LEFT JOIN variant v ON v.id = i.variant_id
            LEFT JOIN product p ON p.id = v.product_id
            WHERE o.business_id = :b $range
            ORDER BY o.created_at, o.id, p.name LIMIT :n
            """.trimIndent(),
        ).param("b", businessId).param("n", limit).param("received", PAYMENT_RECEIVED)
        if (from != null) spec = spec.param("from", Timestamp.from(from)).param("to", Timestamp.from(to!!))
        return spec.query { rs, _ ->
            OrderLineExport(rs.getObject("id", UUID::class.java), rs.instant("created_at")!!, rs.getString("status"), rs.getString("who"),
                rs.getString("phone"), rs.getString("product"), optionsText(rs.strings("option_names"), rs.strings("option_values")), rs.getInt("qty"),
                rs.getLong("unit"), rs.getLong("delivery_fee_minor"), rs.getLong("total_minor"), rs.getLong("paid"),
                rs.getString("delivery_region"), rs.getString("delivery_location"), rs.getBoolean("delivery_by_bus"),
                detailsText(mapper.readValue(rs.getString("details"), Array<LineDetail>::class.java).toList()))
        }.list()
    }

    companion object {
        private val mapper = tools.jackson.module.kotlin.jacksonObjectMapper()

        /** "Message on the cake: Happy birthday Ama; Name: Kofi" for the export's Details column. */
        fun detailsText(details: List<LineDetail>): String? = details.joinToString("; ") { "${it.name}: ${it.value}" }.ifEmpty { null }

        /** "Colour: Black; Size: 42" for the export's Options column; null for a product without options. */
        fun optionsText(names: List<String>, values: List<String>): String? =
            values.mapIndexed { i, v -> names.getOrNull(i)?.let { "$it: $v" } ?: v }.joinToString("; ").ifEmpty { null }

        const val CAN_EXPORT = "hasAuthority('INSIGHTS_VIEW') and @tenant.owns(#businessId)"
        val CONFIRMED = CONFIRMED_STATUSES
        /** Enough for a small shop's whole history; keeps one download bounded. */
        const val MAX_ROWS = 20_000
    }
}

