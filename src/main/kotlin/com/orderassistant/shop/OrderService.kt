package com.orderassistant.shop

import com.orderassistant.domain.OrderStatus
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class OrderLineView(val productName: String, val colour: String?, val size: String?, val qty: Int, val unitPriceMinor: Long)

data class OrderView(
    val id: UUID,
    val status: OrderStatus,
    val deliveryLocation: String?,
    val deliveryTimeText: String?,
    val deliveryFeeMinor: Long,
    val totalMinor: Long,
    /** Sent by bus: [deliveryFeeMinor] takes it to the bus station; the customer pays the bus fare on arrival. */
    val deliveryByBus: Boolean,
    val createdAt: Instant,
    val lines: List<OrderLineView>,
)

sealed interface ConfirmResult {
    data class Confirmed(val order: OrderView) : ConfirmResult
    data class AlreadyConfirmed(val order: OrderView) : ConfirmResult
    /** Stock ran out between proposal and confirmation; nothing was reserved. */
    data class OutOfStock(val order: OrderView, val unavailable: List<OrderLineView>) : ConfirmResult
    data class NotPending(val order: OrderView) : ConfirmResult
    data object NotFound : ConfirmResult
}

/** Orders: proposals (P3.4 proposeOrder) and confirmation with stock reservation (P3.4 confirmOrder). */
@Service
@Profile("!eval")
@Transactional
class OrderService(private val jdbc: JdbcClient) {

    /**
     * Stores a proposal (status PENDING_CONFIRMATION) priced by [Pricing]. Any older pending proposal of this
     * customer is cancelled: only the latest one can be confirmed. Idempotent per [sourceMessageId], so a
     * retried turn returns the same order. Reserves nothing (stock is reserved on confirmation).
     */
    @Transactional
    @PreAuthorize("hasAuthority('ORDER_PROPOSE') and @tenant.owns(#businessId)")
    fun propose(businessId: UUID, customerId: UUID, sourceMessageId: UUID, quote: Quote, deliveryTimeText: String?): OrderView {
        existingFor(sourceMessageId)?.let { return view(businessId, it)!! }
        jdbc.sql(
            """
            UPDATE customer_order SET status = 'CANCELLED', updated_at = now()
            WHERE business_id = :b AND customer_id = :c AND status = 'PENDING_CONFIRMATION'
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).update()
        val orderId = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO customer_order (id, business_id, customer_id, status, delivery_location, delivery_time_text,
                                        delivery_zone_id, delivery_fee_minor, total_minor, source_message_id,
                                        delivery_region, delivery_lat, delivery_lng, delivery_by_bus)
            VALUES (:id, :b, :c, 'PENDING_CONFIRMATION', :loc, :time, :zone, :fee, :total, :src,
                    :region, :lat, :lng, :bus)
            """.trimIndent(),
        ).param("id", orderId).param("b", businessId).param("c", customerId)
            .param("loc", quote.delivery.address).param("time", deliveryTimeText).param("zone", quote.delivery.zoneId)
            .param("region", quote.delivery.region)
            .param("lat", quote.delivery.pin?.lat).param("lng", quote.delivery.pin?.lng).param("bus", quote.delivery.byBus)
            .param("fee", quote.deliveryFeeMinor).param("total", quote.totalMinor).param("src", sourceMessageId).update()
        for (line in quote.lines) {
            jdbc.sql(
                "INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:id, :b, :o, :v, :q, :p)",
            ).param("id", UUID.randomUUID()).param("b", businessId).param("o", orderId)
                .param("v", line.variant.id).param("q", line.qty).param("p", line.unitPriceMinor).update()
        }
        return view(businessId, orderId)!!
    }

    /**
     * Confirms a pending order of this customer: reserves stock for every line or for none, then sets CONFIRMED.
     * Safe to repeat: a second confirmation reports [ConfirmResult.AlreadyConfirmed] and reserves nothing.
     */
    @Transactional
    @PreAuthorize("hasAuthority('ORDER_CONFIRM') and @tenant.owns(#businessId)")
    fun confirm(businessId: UUID, customerId: UUID, orderId: UUID): ConfirmResult {
        val status = jdbc.sql(
            "SELECT status FROM customer_order WHERE id = :o AND business_id = :b AND customer_id = :c FOR UPDATE",
        ).param("o", orderId).param("b", businessId).param("c", customerId)
            .query(String::class.java).optional().orElse(null) ?: return ConfirmResult.NotFound
        val order = view(businessId, orderId)!!
        when (OrderStatus.valueOf(status)) {
            OrderStatus.PENDING_CONFIRMATION -> Unit
            OrderStatus.CONFIRMED, OrderStatus.PAID, OrderStatus.PART_PAID, OrderStatus.OUT_FOR_DELIVERY, OrderStatus.DELIVERED ->
                return ConfirmResult.AlreadyConfirmed(order)
            OrderStatus.CANCELLED -> return ConfirmResult.NotPending(order)
        }
        val items = jdbc.sql("SELECT variant_id, qty FROM order_item WHERE order_id = :o AND business_id = :b ORDER BY id")
            .param("o", orderId).param("b", businessId)
            .query { rs, _ -> rs.getObject("variant_id", UUID::class.java) to rs.getInt("qty") }.list()
        // Lock the variants in a fixed order so two confirmations can't deadlock.
        val unavailable = mutableListOf<UUID>()
        for ((variantId, qty) in items.sortedBy { it.first }) {
            val reserved = jdbc.sql(
                "UPDATE variant SET reserved = reserved + :q WHERE id = :v AND business_id = :b AND stock - reserved >= :q",
            ).param("q", qty).param("v", variantId).param("b", businessId).update()
            if (reserved == 0) unavailable += variantId
        }
        if (unavailable.isNotEmpty()) {
            // Undo the reservations made above by rolling back this transaction's writes.
            org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
            val names = unavailableLines(businessId, orderId, unavailable)
            return ConfirmResult.OutOfStock(order, names)
        }
        jdbc.sql("UPDATE customer_order SET status = 'CONFIRMED', updated_at = now() WHERE id = :o")
            .param("o", orderId).update()
        return ConfirmResult.Confirmed(view(businessId, orderId)!!)
    }

    /**
     * Console test chat (Phase S, S.5): cancels this customer's confirmed orders and gives their reserved stock
     * back. Returns how many were cancelled. Only ever called for test customers.
     */
    @Transactional
    @PreAuthorize("hasAuthority('TEST_CHAT') and @tenant.owns(#businessId)")
    fun cancelConfirmedAndRelease(businessId: UUID, customerId: UUID): Int {
        val orderIds = jdbc.sql(
            "SELECT id FROM customer_order WHERE business_id = :b AND customer_id = :c AND status = 'CONFIRMED' FOR UPDATE",
        ).param("b", businessId).param("c", customerId).query(UUID::class.java).list()
        for (orderId in orderIds) {
            jdbc.sql(
                """
                UPDATE variant v SET reserved = GREATEST(v.reserved - s.qty, 0)
                FROM (SELECT variant_id, SUM(qty) AS qty FROM order_item WHERE order_id = :o AND business_id = :b GROUP BY variant_id) s
                WHERE v.id = s.variant_id
                """.trimIndent(),
            ).param("o", orderId).param("b", businessId).update()
            jdbc.sql("UPDATE customer_order SET status = 'CANCELLED', updated_at = now() WHERE id = :o").param("o", orderId).update()
        }
        return orderIds.size
    }

    fun recentOrders(businessId: UUID, customerId: UUID, limit: Int = 3): List<OrderView> =
        jdbc.sql(
            """
            SELECT id FROM customer_order
            WHERE business_id = :b AND customer_id = :c AND status <> 'CANCELLED'
            ORDER BY created_at DESC LIMIT :n
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).param("n", limit)
            .query(UUID::class.java).list().filterNotNull().mapNotNull { view(businessId, it) }

    fun pendingOrder(businessId: UUID, customerId: UUID): OrderView? =
        jdbc.sql(
            """
            SELECT id FROM customer_order
            WHERE business_id = :b AND customer_id = :c AND status = 'PENDING_CONFIRMATION'
            ORDER BY created_at DESC LIMIT 1
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId)
            .query(UUID::class.java).optional().orElse(null)?.let { view(businessId, it) }

    fun view(businessId: UUID, orderId: UUID): OrderView? {
        val lines = jdbc.sql(
            """
            SELECT p.name, v.colour, v.size, i.qty, i.unit_price_minor
            FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id
            WHERE i.order_id = :o AND i.business_id = :b ORDER BY p.name, v.colour, v.size
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId)
            .query { rs, _ ->
                OrderLineView(rs.getString("name"), rs.getString("colour"), rs.getString("size"), rs.getInt("qty"), rs.getLong("unit_price_minor"))
            }.list()
        return jdbc.sql(
            """
            SELECT id, status, delivery_location, delivery_time_text, delivery_fee_minor, total_minor, created_at,
                   delivery_by_bus
            FROM customer_order WHERE id = :o AND business_id = :b
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId)
            .query { rs, _ ->
                OrderView(
                    rs.getObject("id", UUID::class.java), OrderStatus.valueOf(rs.getString("status")),
                    rs.getString("delivery_location"), rs.getString("delivery_time_text"),
                    rs.getLong("delivery_fee_minor"), rs.getLong("total_minor"), rs.getBoolean("delivery_by_bus"),
                    rs.getTimestamp("created_at").toInstant(), lines,
                )
            }.optional().orElse(null)
    }

    private fun existingFor(sourceMessageId: UUID): UUID? =
        jdbc.sql("SELECT id FROM customer_order WHERE source_message_id = :s")
            .param("s", sourceMessageId).query(UUID::class.java).optional().orElse(null)

    private fun unavailableLines(businessId: UUID, orderId: UUID, variantIds: List<UUID>): List<OrderLineView> =
        jdbc.sql(
            """
            SELECT p.name, v.colour, v.size, i.qty, i.unit_price_minor
            FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id
            WHERE i.order_id = :o AND i.business_id = :b AND i.variant_id IN (:vs)
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId).param("vs", variantIds)
            .query { rs, _ ->
                OrderLineView(rs.getString("name"), rs.getString("colour"), rs.getString("size"), rs.getInt("qty"), rs.getLong("unit_price_minor"))
            }.list()
}
