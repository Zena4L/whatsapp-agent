package com.orderassistant.shop

import com.orderassistant.sql.strings

import com.orderassistant.domain.OrderStatus
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.UUID

/**
 * One line of an order as customers and sellers read it; [choice] is "black, size 42" (null for a product without
 * options). [listPriceMinor] is the product's own price now, so a lower [unitPriceMinor] shows as a quantity price.
 */
data class OrderLineView(
    val productName: String,
    val choice: String?,
    val qty: Int,
    val unitPriceMinor: Long,
    val productId: java.util.UUID? = null,
    val details: List<LineDetail> = emptyList(),
    val listPriceMinor: Long = unitPriceMinor,
)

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
    /** Pre-order deposit to pay first (Phase C.2); 0 when nothing is a pre-order. */
    val depositMinor: Long = 0,
    /** A booked service's time (Phase C.3), and whether it's at the customer's home (null: no booking). */
    val scheduledAt: Instant? = null,
    val scheduledEnd: Instant? = null,
    val serviceAtHome: Boolean? = null,
    /** Collected from the shop instead of delivered (Phase C.4). */
    val pickup: Boolean = false,
)

sealed interface ConfirmResult {
    data class Confirmed(val order: OrderView) : ConfirmResult
    data class AlreadyConfirmed(val order: OrderView) : ConfirmResult
    /**
     * Stock ran out between proposal and confirmation, or a made-to-order item reached its daily limit ([fullToday]);
     * nothing was reserved.
     */
    data class OutOfStock(val order: OrderView, val unavailable: List<OrderLineView>, val fullToday: List<OrderLineView> = emptyList()) : ConfirmResult
    data class NotPending(val order: OrderView) : ConfirmResult
    /** The booked time was taken by another confirmed booking since the proposal; nothing was confirmed. */
    data class SlotTaken(val order: OrderView) : ConfirmResult
    data object NotFound : ConfirmResult
}

/** Who changed an order's status (order_event.actor). */
enum class Actor { AGENT, CUSTOMER, SELLER, SYSTEM }

/** Payment statuses that mean money arrived (MANUAL rows are RECEIVED; providers' webhooks later). */
val PAYMENT_RECEIVED = listOf("RECEIVED", "SUCCESS", "PAID")

/** Orders the customer said yes to and the seller hasn't cancelled: what "ordered" and "spent" count. */
val CONFIRMED_STATUSES = listOf("CONFIRMED", "PAID", "PART_PAID", "OUT_FOR_DELIVERY", "DELIVERED")

/** Phase I.5: what happened to a manual payment the seller entered. */
sealed interface PaymentResult {
    data object Recorded : PaymentResult
    data object NotFound : PaymentResult
    /** Only confirmed orders take payments: not a price still waiting, not a cancelled order. */
    data class NotAllowed(val current: OrderStatus) : PaymentResult
    /** More than is still owed (a typo like 4500 for 450 would otherwise mark the order paid). */
    data class TooMuch(val owedMinor: Long) : PaymentResult
}

sealed interface StatusChange {
    data class Done(val from: OrderStatus, val order: OrderView) : StatusChange
    data class NotAllowed(val current: OrderStatus) : StatusChange
    data object NotFound : StatusChange
}

/** Orders: proposals (P3.4 proposeOrder) and confirmation with stock reservation (P3.4 confirmOrder). */
@Service
@Profile("!eval")
@Transactional
class OrderService(private val jdbc: JdbcClient, private val mapper: ObjectMapper) {

    /**
     * Stores a proposal (status PENDING_CONFIRMATION) priced by [Pricing]. Any older pending proposal of this
     * customer is cancelled: only the latest one can be confirmed. Idempotent per [sourceMessageId], so a
     * retried turn returns the same order. Reserves nothing (stock is reserved on confirmation).
     */
    @Transactional
    @PreAuthorize("hasAuthority('ORDER_PROPOSE') and @tenant.owns(#businessId)")
    fun propose(businessId: UUID, customerId: UUID, sourceMessageId: UUID, quote: Quote, deliveryTimeText: String?, slot: BookedSlot? = null, pickup: Boolean = false): OrderView {
        existingFor(sourceMessageId)?.let { return view(businessId, it)!! }
        val superseded = jdbc.sql(
            """
            UPDATE customer_order SET status = 'CANCELLED', updated_at = now()
            WHERE business_id = :b AND customer_id = :c AND status = 'PENDING_CONFIRMATION'
            RETURNING id
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).query(UUID::class.java).list().filterNotNull()
        superseded.forEach { event(businessId, it, OrderStatus.PENDING_CONFIRMATION, OrderStatus.CANCELLED, Actor.AGENT, "superseded") }
        val orderId = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO customer_order (id, business_id, customer_id, status, delivery_location, delivery_time_text,
                                        delivery_zone_id, delivery_fee_minor, total_minor, source_message_id,
                                        delivery_region, delivery_lat, delivery_lng, delivery_by_bus, deposit_minor,
                                        scheduled_at, scheduled_end, service_location, pickup)
            VALUES (:id, :b, :c, 'PENDING_CONFIRMATION', :loc, :time, :zone, :fee, :total, :src,
                    :region, :lat, :lng, :bus, :deposit, :start, :end, :where, :pickup)
            """.trimIndent(),
        ).param("id", orderId).param("b", businessId).param("c", customerId)
            .param("loc", quote.delivery.address.ifBlank { null }).param("time", deliveryTimeText)
            .param("start", slot?.start?.let(java.sql.Timestamp::from)).param("end", slot?.end?.let(java.sql.Timestamp::from))
            .param("where", slot?.let { if (it.atHome) "HOME" else "SHOP" }).param("zone", quote.delivery.zoneId)
            .param("region", quote.delivery.region)
            .param("lat", quote.delivery.pin?.lat).param("lng", quote.delivery.pin?.lng).param("bus", quote.delivery.byBus)
            .param("fee", quote.deliveryFeeMinor).param("total", quote.totalMinor).param("src", sourceMessageId)
            .param("deposit", quote.depositMinor).param("pickup", pickup).update()
        for (line in quote.lines) {
            jdbc.sql(
                """
                INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor, details)
                VALUES (:id, :b, :o, :v, :q, :p, CAST(:d AS jsonb))
                """.trimIndent(),
            ).param("id", UUID.randomUUID()).param("b", businessId).param("o", orderId)
                .param("v", line.variant.id).param("q", line.qty).param("p", line.unitPriceMinor)
                .param("d", mapper.writeValueAsString(line.details)).update()
        }
        event(businessId, orderId, null, OrderStatus.PENDING_CONFIRMATION, Actor.AGENT, null)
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
        if (order.scheduledAt != null && !slotStillFree(businessId, orderId, order.scheduledAt, order.scheduledEnd!!)) return ConfirmResult.SlotTaken(order)
        data class Item(val variantId: UUID, val productId: UUID, val qty: Int, val tracksStock: Boolean, val dailyCap: Int?)
        val items = jdbc.sql(
            """
            SELECT i.variant_id, v.product_id, i.qty, p.selling_mode, p.daily_cap
            FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id
            WHERE i.order_id = :o AND i.business_id = :b ORDER BY i.id
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId)
            .query { rs, _ ->
                val mode = SellingMode.valueOf(rs.getString("selling_mode"))
                Item(rs.getObject("variant_id", UUID::class.java), rs.getObject("product_id", UUID::class.java), rs.getInt("qty"), mode.tracksStock,
                    (rs.getObject("daily_cap") as Int?)?.takeIf { mode == SellingMode.MADE_TO_ORDER })
            }.list()
        val unavailable = mutableListOf<UUID>()
        val fullToday = mutableListOf<UUID>()
        // Made to order / pre-order: nothing to reserve, but the option and product must still be on sale, and a
        // daily limit is checked under the product's row lock so two confirmations can't both take the last one.
        for ((productId, lines) in items.filterNot { it.tracksStock }.groupBy { it.productId }.toSortedMap()) {
            val onSale = lines.all { item ->
                jdbc.sql("SELECT count(*) FROM variant v JOIN product p ON p.id = v.product_id WHERE v.id = :v AND v.active AND p.active")
                    .param("v", item.variantId).query(Long::class.java).single() > 0
            }
            if (!onSale) { unavailable += lines.map { it.variantId }; continue }
            val cap = lines.first().dailyCap ?: continue
            jdbc.sql("SELECT id FROM product WHERE id = :p FOR UPDATE").param("p", productId).query(UUID::class.java).single()
            val today = jdbc.sql(
                """
                SELECT coalesce(sum(i.qty), 0) FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN customer_order o ON o.id = i.order_id
                WHERE v.product_id = :p AND o.status IN (:confirmed)
                  AND o.created_at >= date_trunc('day', now() AT TIME ZONE 'Africa/Accra') AT TIME ZONE 'Africa/Accra'
                """.trimIndent(),
            ).param("p", productId).param("confirmed", CONFIRMED_STATUSES).query(Long::class.java).single()
            if (today + lines.sumOf { it.qty } > cap) fullToday += lines.map { it.variantId }
        }
        // Lock the variants in a fixed order so two confirmations can't deadlock.
        for ((variantId, qty) in items.filter { it.tracksStock }.map { it.variantId to it.qty }.sortedBy { it.first }) {
            val reserved = jdbc.sql(
                // Only an option and product still on sale: a price sent before the seller removed it can't be confirmed.
                """
                UPDATE variant v SET reserved = v.reserved + :q
                WHERE v.id = :v AND v.business_id = :b AND v.active AND v.stock - v.reserved >= :q
                  AND EXISTS (SELECT 1 FROM product p WHERE p.id = v.product_id AND p.active)
                """.trimIndent(),
            ).param("q", qty).param("v", variantId).param("b", businessId).update()
            if (reserved == 0) unavailable += variantId
        }
        if (unavailable.isNotEmpty() || fullToday.isNotEmpty()) {
            // Undo the reservations made above by rolling back this transaction's writes.
            org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
            return ConfirmResult.OutOfStock(order, unavailableLines(businessId, orderId, unavailable), unavailableLines(businessId, orderId, fullToday))
        }
        jdbc.sql("UPDATE customer_order SET status = 'CONFIRMED', updated_at = now() WHERE id = :o")
            .param("o", orderId).update()
        event(businessId, orderId, OrderStatus.PENDING_CONFIRMATION, OrderStatus.CONFIRMED, Actor.CUSTOMER, null)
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
        ).param("b", businessId).param("c", customerId).query(UUID::class.java).list().filterNotNull()
        for (orderId in orderIds) {
            releaseReserved(businessId, orderId)
            jdbc.sql("UPDATE customer_order SET status = 'CANCELLED', updated_at = now() WHERE id = :o").param("o", orderId).update()
            event(businessId, orderId, OrderStatus.CONFIRMED, OrderStatus.CANCELLED, Actor.SYSTEM, "test chat")
        }
        return orderIds.size
    }

    /**
     * Phase I.5, the seller moves an order on. Out for delivery: from confirmed (paid or not). Delivered: from
     * confirmed or out for delivery; the reserved stock is then taken off the shelf (stock and reserved both drop).
     */
    @Transactional
    @PreAuthorize("hasAuthority('ORDER_MANAGE') and @tenant.owns(#businessId)")
    fun advance(businessId: UUID, orderId: UUID, to: OrderStatus, sellerUserId: UUID?): StatusChange {
        val from = lockStatus(businessId, orderId) ?: return StatusChange.NotFound
        val allowed = when (to) {
            OrderStatus.OUT_FOR_DELIVERY -> from in setOf(OrderStatus.CONFIRMED, OrderStatus.PAID, OrderStatus.PART_PAID)
            OrderStatus.DELIVERED -> from in setOf(OrderStatus.CONFIRMED, OrderStatus.PAID, OrderStatus.PART_PAID, OrderStatus.OUT_FOR_DELIVERY)
            else -> false
        }
        if (!allowed) return StatusChange.NotAllowed(from)
        if (to == OrderStatus.DELIVERED) {
            jdbc.sql(
                """
                UPDATE variant v SET stock = GREATEST(v.stock - s.qty, 0), reserved = GREATEST(v.reserved - s.qty, 0)
                FROM (SELECT variant_id, SUM(qty) AS qty FROM order_item WHERE order_id = :o AND business_id = :b GROUP BY variant_id) s
                WHERE v.id = s.variant_id AND v.business_id = :b
                """.trimIndent(),
            ).param("o", orderId).param("b", businessId).update()
        }
        setStatus(orderId, to)
        event(businessId, orderId, from, to, Actor.SELLER, null, sellerUserId)
        return StatusChange.Done(from, view(businessId, orderId)!!)
    }

    /** Phase I.5: the seller cancels an order that isn't delivered yet; reserved stock goes back on sale. */
    @Transactional
    @PreAuthorize("hasAuthority('ORDER_MANAGE') and @tenant.owns(#businessId)")
    fun cancelBySeller(businessId: UUID, orderId: UUID, reason: String?, sellerUserId: UUID?): StatusChange {
        val from = lockStatus(businessId, orderId) ?: return StatusChange.NotFound
        if (from == OrderStatus.DELIVERED || from == OrderStatus.CANCELLED) return StatusChange.NotAllowed(from)
        if (from != OrderStatus.PENDING_CONFIRMATION) releaseReserved(businessId, orderId)
        setStatus(orderId, OrderStatus.CANCELLED)
        event(businessId, orderId, from, OrderStatus.CANCELLED, Actor.SELLER, reason?.trim()?.take(200)?.ifEmpty { null }, sellerUserId)
        return StatusChange.Done(from, view(businessId, orderId)!!)
    }

    /**
     * Phase I.5: money the seller says they received outside the app (cash, MoMo to their own number). Stored as a
     * MANUAL payment; the order's status is not changed: "paid" is shown from the payments' total (Decision Log).
     */
    @Transactional
    @PreAuthorize("hasAuthority('ORDER_MANAGE') and @tenant.owns(#businessId)")
    fun recordManualPayment(businessId: UUID, orderId: UUID, amountMinor: Long, method: String, note: String?, sellerUserId: UUID?): PaymentResult {
        require(amountMinor > 0) { "Amount must be positive" }
        // Checked under the order's row lock, so a cancel or another payment can't slip in between.
        val status = lockStatus(businessId, orderId) ?: return PaymentResult.NotFound
        if (status == OrderStatus.CANCELLED || status == OrderStatus.PENDING_CONFIRMATION) return PaymentResult.NotAllowed(status)
        val owed = jdbc.sql(
            """
            SELECT o.total_minor - coalesce((SELECT sum(p.amount_minor) FROM payment p WHERE p.order_id = o.id AND p.status IN (:received)), 0)
            FROM customer_order o WHERE o.id = :o AND o.business_id = :b
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId).param("received", PAYMENT_RECEIVED).query(Long::class.java).single()
        if (amountMinor > owed) return PaymentResult.TooMuch(owed.coerceAtLeast(0))
        jdbc.sql(
            """
            INSERT INTO payment (id, business_id, order_id, provider, provider_ref, amount_minor, status, raw)
            VALUES (:id, :b, :o, 'MANUAL', :ref, :amt, 'RECEIVED', CAST(:raw AS jsonb))
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("o", orderId).param("ref", UUID.randomUUID().toString())
            .param("amt", amountMinor)
            .param("raw", mapper.writeValueAsString(
                mapOf("method" to method, "note" to note?.take(200), "sellerUserId" to sellerUserId?.toString()),
            )).update()
        return PaymentResult.Recorded
    }

    /**
     * Fewer than the shop's capacity confirmed bookings overlap this one. Bookings of one shop are checked one at a
     * time (the business row is locked), so two customers can't both take the last place.
     */
    private fun slotStillFree(businessId: UUID, orderId: UUID, start: Instant, end: Instant): Boolean {
        val capacity = jdbc.sql("SELECT service_capacity FROM business WHERE id = :b FOR UPDATE").param("b", businessId).query(Int::class.java).single()
        val overlapping = jdbc.sql(
            """
            SELECT count(*) FROM customer_order
            WHERE business_id = :b AND id <> :o AND status IN (:confirmed) AND scheduled_at < :end AND scheduled_end > :start
            """.trimIndent(),
        ).param("b", businessId).param("o", orderId).param("confirmed", CONFIRMED_STATUSES)
            .param("start", java.sql.Timestamp.from(start)).param("end", java.sql.Timestamp.from(end)).query(Long::class.java).single()
        return overlapping < capacity
    }

    private fun lockStatus(businessId: UUID, orderId: UUID): OrderStatus? =
        jdbc.sql("SELECT status FROM customer_order WHERE id = :o AND business_id = :b FOR UPDATE")
            .param("o", orderId).param("b", businessId).query(String::class.java).optional().orElse(null)
            ?.let(OrderStatus::valueOf)

    private fun setStatus(orderId: UUID, to: OrderStatus) {
        jdbc.sql("UPDATE customer_order SET status = :s, updated_at = now() WHERE id = :o").param("s", to.name).param("o", orderId).update()
    }

    private fun releaseReserved(businessId: UUID, orderId: UUID) {
        jdbc.sql(
            """
            UPDATE variant v SET reserved = GREATEST(v.reserved - s.qty, 0),
                                 -- a retired option keeps nothing to sell: its stock shrinks with the reservation
                                 stock = CASE WHEN v.active THEN v.stock ELSE GREATEST(v.stock - s.qty, 0) END
            FROM (SELECT variant_id, SUM(qty) AS qty FROM order_item WHERE order_id = :o AND business_id = :b GROUP BY variant_id) s
            WHERE v.id = s.variant_id AND v.business_id = :b
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId).update()
    }

    private fun event(businessId: UUID, orderId: UUID, from: OrderStatus?, to: OrderStatus, actor: Actor, reason: String?, sellerUserId: UUID? = null) {
        jdbc.sql(
            """
            INSERT INTO order_event (id, business_id, order_id, from_status, to_status, actor, reason, seller_user_id)
            VALUES (:id, :b, :o, :f, :t, :a, :r, :s)
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("o", orderId).param("f", from?.name)
            .param("t", to.name).param("a", actor.name).param("r", reason).param("s", sellerUserId).update()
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

    /** [customerId], when given, must own the order (a button press names an order id; SEC.8). */
    fun view(businessId: UUID, orderId: UUID, customerId: UUID? = null): OrderView? {
        val lines = jdbc.sql(
            """
            SELECT $LINE_COLUMNS
            FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id
            WHERE i.order_id = :o AND i.business_id = :b ORDER BY p.name, v.option_values
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId)
            .query { rs, _ ->
                lineView(rs)
            }.list()
        return jdbc.sql(
            """
            SELECT id, status, delivery_location, delivery_time_text, delivery_fee_minor, total_minor, created_at,
                   delivery_by_bus, deposit_minor, scheduled_at, scheduled_end, service_location, pickup
            FROM customer_order WHERE id = :o AND business_id = :b AND (CAST(:c AS uuid) IS NULL OR customer_id = CAST(:c AS uuid))
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId).param("c", customerId)
            .query { rs, _ ->
                OrderView(
                    rs.getObject("id", UUID::class.java), OrderStatus.valueOf(rs.getString("status")),
                    rs.getString("delivery_location"), rs.getString("delivery_time_text"),
                    rs.getLong("delivery_fee_minor"), rs.getLong("total_minor"), rs.getBoolean("delivery_by_bus"),
                    rs.getTimestamp("created_at").toInstant(), lines, rs.getLong("deposit_minor"),
                    rs.getTimestamp("scheduled_at")?.toInstant(), rs.getTimestamp("scheduled_end")?.toInstant(),
                    rs.getString("service_location")?.let { it == "HOME" }, rs.getBoolean("pickup"),
                )
            }.optional().orElse(null)
    }

    private fun existingFor(sourceMessageId: UUID): UUID? =
        jdbc.sql("SELECT id FROM customer_order WHERE source_message_id = :s")
            .param("s", sourceMessageId).query(UUID::class.java).optional().orElse(null)

    private fun unavailableLines(businessId: UUID, orderId: UUID, variantIds: List<UUID>): List<OrderLineView> =
        if (variantIds.isEmpty()) emptyList() else jdbc.sql(
            """
            SELECT $LINE_COLUMNS
            FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id
            WHERE i.order_id = :o AND i.business_id = :b AND i.variant_id IN (:vs)
            """.trimIndent(),
        ).param("o", orderId).param("b", businessId).param("vs", variantIds)
            .query { rs, _ ->
                lineView(rs)
            }.list()

    private fun lineView(rs: java.sql.ResultSet) = OrderLineView(
        rs.getString("name"), describeOptions(rs.strings("option_names"), rs.strings("option_values")).ifEmpty { null },
        rs.getInt("qty"), rs.getLong("unit_price_minor"), rs.getObject("product_id", UUID::class.java),
        mapper.readValue(rs.getString("details"), Array<LineDetail>::class.java).toList(), rs.getLong("price_minor"),
    )

    private companion object {
        const val LINE_COLUMNS = "p.name, p.option_names, v.option_values, i.qty, i.unit_price_minor, p.id AS product_id, i.details::text AS details, p.price_minor"
    }
}
