package com.orderassistant.orders

import com.orderassistant.agent.ReplyComposer
import com.orderassistant.domain.Business
import com.orderassistant.domain.OrderStatus
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.ShopContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class OrdersViewTest {

    private val zone = ZoneId.of("Africa/Accra")
    private val at = Instant.parse("2026-12-31T10:00:00Z")

    @Test
    fun `payment badge comes from the payments recorded`() {
        assertEquals("Unpaid" to "plain", OrdersView.payment("CONFIRMED", 92000, 0))
        assertEquals("Part paid" to "warn", OrdersView.payment("OUT_FOR_DELIVERY", 92000, 45000))
        assertEquals("Paid" to "brand", OrdersView.payment("CONFIRMED", 92000, 92000))
        assertEquals(null to "plain", OrdersView.payment("PENDING_CONFIRMATION", 92000, 0))
    }

    @Test
    fun `amounts the seller types`() {
        assertEquals(45000L, OrdersView.parseAmount("450"))
        assertEquals(45050L, OrdersView.parseAmount(" 450.50 "))
        assertEquals(120000L, OrdersView.parseAmount("1,200"))
        assertEquals(1000L, OrdersView.parseAmount("GHS 10"))
        for (bad in listOf("", "abc", "-5", "0", "1.234", null)) assertNull(OrdersView.parseAmount(bad), bad.toString())
    }

    @Test
    fun `the timeline says who did what`() {
        val t = OrdersView.timeline(listOf(
            OrderEventRow(null, "PENDING_CONFIRMATION", "AGENT", null, null, at),
            OrderEventRow("PENDING_CONFIRMATION", "CONFIRMED", "CUSTOMER", null, null, at.plusSeconds(60)),
            OrderEventRow("CONFIRMED", "CANCELLED", "SELLER", "out of stock", "Ama", at.plusSeconds(3600)),
            OrderEventRow("PENDING_CONFIRMATION", "CANCELLED", "AGENT", "superseded", null, at),
        ), zone)
        assertEquals(listOf("Price sent", "Confirmed", "Cancelled", "Replaced by a newer price"), t.map { it.label })
        assertEquals(listOf("by the bot", "by the customer", "by Ama · out of stock", "by the bot"), t.map { it.detail })
        assertEquals("31 Dec, 10:01", t[1].when_)
        assertEquals("bad", t[2].tone)
    }

    @Test
    fun `references and waiting times`() {
        assertEquals("#3F2A9C", OrdersView.ref(UUID.fromString("3f2a9c11-0000-0000-0000-000000000000")))
        assertEquals("3 h", OrdersView.age(at, at.plusSeconds(3 * 3600 + 120)))
        assertEquals("2 days", OrdersView.age(at, at.plusSeconds(50 * 3600)))
    }

    @Test
    fun `customer notices carry database amounts`() {
        val business = Business(UUID.randomUUID(), "Ama's Closet", "PNID", "GHS")
        val composer = ReplyComposer(ShopContext(business, null, null, emptyList(), emptyList()))
        val order = OrderView(UUID.randomUUID(), OrderStatus.OUT_FOR_DELIVERY, "Kumasi", null, 2500, 92500, true, at,
            listOf(OrderLineView("Air sneakers", "black, size 42", 2, 45000)))
        assertEquals("Good news: your order (2 × Air sneakers (black, size 42)) from Ama's Closet is on its way. It's going by bus: please pay the bus fare when you collect it.",
            composer.sellerUpdate(order).content)
        assertEquals("Sorry, Ama's Closet has cancelled your order (2 × Air sneakers (black, size 42)). Reason: out of stock. Message us here if you have any questions.",
            composer.sellerUpdate(order.copy(status = OrderStatus.CANCELLED), "out of stock").content)
        assertEquals("Ama's Closet has received GHS 500 for your order. Thank you! GHS 425 is left to pay.",
            composer.paymentReceived(order, 50000, 50000).content)
        assertEquals("Ama's Closet has received GHS 425 for your order. Thank you! Your order is fully paid.",
            composer.paymentReceived(order, 42500, 92500).content)
    }
}
