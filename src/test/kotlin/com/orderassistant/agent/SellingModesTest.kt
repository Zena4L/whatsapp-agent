package com.orderassistant.agent

import com.orderassistant.console.SellingTerms
import com.orderassistant.delivery.DeliveryQuote
import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.ItemDetail
import com.orderassistant.shop.LineDetail
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.PriceBreak
import com.orderassistant.shop.Pricing
import com.orderassistant.shop.Selling
import com.orderassistant.shop.SellingMode
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Phase C.2: selling modes, custom details and quantity prices, decided in code. */
class SellingModesTest {
    private val biz = Business(UUID.randomUUID(), "Shop", "PN")

    private fun product(code: String, values: List<String>, stock: Int, selling: Selling, orderedToday: Int = 0, price: Long = 10000): ShopProduct {
        val id = UUID.randomUUID()
        val variants = values.map { Variant(UUID.randomUUID(), biz.id, id, listOf(it), stock, 0) }
        return ShopProduct(id, code, code, emptyList(), null, price, null, variants, listOf("Flavour"), selling, orderedToday)
    }

    private val cake = product("CAKE", listOf("chocolate", "vanilla"), stock = 0,
        selling = Selling(SellingMode.MADE_TO_ORDER, leadDays = 2, dailyCap = 5, details = listOf("Message on the cake")), orderedToday = 3)
    private val wig = product("WIG", listOf("straight"), stock = 0, selling = Selling(SellingMode.PRE_ORDER, arrivesInDays = 14, depositPercent = 30), price = 85000)
    private val jacket = product("JKT", listOf("denim"), stock = 1, selling = Selling(SellingMode.ONE_OFF))
    private val cupcake = product("CUP", listOf("red", "blue"), stock = 50, selling = Selling(priceBreaks = listOf(PriceBreak(6, 2000), PriceBreak(12, 1800))), price = 2500)
    private val shop = ShopContext(biz, null, null, listOf(cake, wig, jacket, cupcake), listOf(DeliveryZone(UUID.randomUUID(), "Madina", emptyList(), 2500)))

    private fun order(vararg items: RequestedItem, location: String? = "Madina") = CustomerIntent(IntentType.PLACE_ORDER, items.toList(), location)
    private fun missing(intent: CustomerIntent, details: List<ItemDetail> = emptyList()) = Router.firstMissing(intent, shop, details)
    private val message = listOf(ItemDetail("CAKE", "Message on the cake", "Happy birthday Ama"))

    @Test
    fun `made to order and pre-order items need no stock`() {
        assertEquals(null, missing(order(RequestedItem("CAKE", options = listOf("vanilla"))), message))
        assertEquals(null, missing(order(RequestedItem("WIG", options = listOf("straight"), qty = 3))))
    }

    @Test
    fun `a daily limit counts what was confirmed today and every line of the product`() {
        assertEquals(Missing.FullToday(0, "CAKE", 2), missing(order(RequestedItem("CAKE", options = listOf("vanilla"), qty = 3)), message))
        assertEquals(Missing.FullToday(0, "CAKE", 2), missing(order(RequestedItem("CAKE", options = listOf("vanilla")), RequestedItem("CAKE", options = listOf("chocolate"), qty = 2)), message))
        val full = shop.copy(products = listOf(cake.copy(orderedToday = 5)))
        assertEquals(Missing.FullToday(0, "CAKE", 0), Router.firstMissing(order(RequestedItem("CAKE", options = listOf("vanilla"))), full, message))
    }

    @Test
    fun `a one of a kind item can be ordered once`() {
        assertEquals(null, missing(order(RequestedItem("JKT", options = listOf("denim")))))
        assertEquals(Missing.Stock(0, "JKT", listOf("denim"), 1), missing(order(RequestedItem("JKT", options = listOf("denim"), qty = 2))))
        val sold = shop.copy(products = listOf(jacket.copy(variants = jacket.variants.map { it.copy(reserved = 1) })))
        assertEquals(Missing.Stock(0, "JKT", listOf("denim"), 0), Router.firstMissing(order(RequestedItem("JKT", options = listOf("denim"))), sold))
        assertTrue(ReplyComposer(sold).clarify(Missing.Stock(0, "JKT", listOf("denim"), 0)).reply.content.contains("just been sold: it was one of a kind"))
    }

    @Test
    fun `custom details are asked after the options and before the address`() {
        assertEquals(Missing.Option(0, "CAKE", "Flavour"), missing(order(RequestedItem("CAKE"), location = null)))
        assertEquals(Missing.Detail(0, "CAKE", "Message on the cake"), missing(order(RequestedItem("CAKE", options = listOf("vanilla")), location = null)))
        assertEquals(Missing.Location, missing(order(RequestedItem("CAKE", options = listOf("vanilla")), location = null), message))
        val asked = ReplyComposer(shop).clarify(Missing.Detail(0, "CAKE", "Message on the cake"))
        assertEquals(Asked(Field.DETAIL, 0, option = "Message on the cake"), asked.asked)
        assertEquals("For the CAKE, please send the message on the cake. I'll use your words exactly as you write them.", asked.reply.content)
    }

    @Test
    fun `a detail answer is kept word for word and replaces an earlier one`() {
        val first = Drafts.withDetail(emptyList(), "CAKE", "Message on the cake", "  Happy birthday Ama! 🎂 ")
        assertEquals(listOf(ItemDetail("CAKE", "Message on the cake", "Happy birthday Ama! 🎂")), first)
        val second = Drafts.withDetail(first, "cake", "message on the cake", "Congrats Kofi")
        assertEquals(listOf(ItemDetail("cake", "message on the cake", "Congrats Kofi")), second)
        assertEquals(Selling.MAX_DETAIL_ANSWER, Drafts.withDetail(emptyList(), "CAKE", "M", "x".repeat(500)).single().value.length)
    }

    @Test
    fun `quantity prices count the product across lines, and details go on the line`() {
        val lines = Router.lines(order(RequestedItem("CUP", options = listOf("red"), qty = 4), RequestedItem("CUP", options = listOf("blue"), qty = 3)), shop)
        assertEquals(listOf(2000L, 2000L), lines.map { it.unitPriceMinor }, "7 in all reach the 6+ price")
        assertEquals(1800L, Router.lines(order(RequestedItem("CUP", options = listOf("red"), qty = 12)), shop).single().unitPriceMinor)
        assertEquals(2500L, Router.lines(order(RequestedItem("CUP", options = listOf("red"), qty = 5)), shop).single().unitPriceMinor)
        val cakeLine = Router.lines(order(RequestedItem("CAKE", options = listOf("vanilla"))), shop, message).single()
        assertEquals(listOf(LineDetail("Message on the cake", "Happy birthday Ama")), cakeLine.details)
    }

    @Test
    fun `a pre-order deposit is its percent of the pre-order lines, rounded up`() {
        val quote = Pricing.quote(
            Router.lines(order(RequestedItem("WIG", options = listOf("straight")), RequestedItem("CUP", options = listOf("red"), qty = 1)), shop),
            DeliveryQuote("Madina", 2500),
        )
        assertEquals(85000 * 30 / 100L, quote.depositMinor, "only the wig")
        val odd = Pricing.quote(Router.lines(order(RequestedItem("WIG", options = listOf("straight"))), shop.copy(products = listOf(wig.copy(priceMinor = 3333)))), DeliveryQuote("Madina", 0))
        assertEquals(1000L, odd.depositMinor, "999.9 rounds up to 1000")
    }

    @Test
    fun `the proposal shows details word for word, timing, bulk prices and the deposit`() {
        val view = OrderView(
            UUID.randomUUID(), com.orderassistant.domain.OrderStatus.PENDING_CONFIRMATION, "Madina", null, 2500, 115500, false, Instant.now(),
            listOf(
                OrderLineView("Cake", "vanilla", 1, 10000, cake.id, listOf(LineDetail("Message on the cake", "Happy birthday Ama"))),
                OrderLineView("Wig", "straight", 1, 85000, wig.id),
                OrderLineView("Cupcake", "red", 6, 2000, cupcake.id, listPriceMinor = 2500),
            ),
            depositMinor = 25500,
        )
        val text = ReplyComposer(shop).proposal(view).content
        assertTrue(text.contains("   Message on the cake: \"Happy birthday Ama\""), text)
        assertTrue(text.contains("   Made to order: ready in 2 days"), text)
        assertTrue(text.contains("   Pre-order: arrives in about 14 days"), text)
        assertTrue(text.contains("6 × Cupcake (red) — GHS 120 (GHS 20 each, bulk price)"), text)
        assertTrue(text.contains("Deposit to pay first: GHS 255 (30% of the pre-order)"), text)
    }

    @Test
    fun `the seller's selling terms are checked`() {
        fun clean(vararg p: Pair<String, String>) = SellingTerms.clean(p.toMap(), 2500)
        assertEquals(Selling(), clean().getOrThrow())
        assertEquals(
            Selling(SellingMode.MADE_TO_ORDER, leadDays = 2, dailyCap = 10, details = listOf("Message on the cake", "Na me"), priceBreaks = listOf(PriceBreak(6, 2000), PriceBreak(12, 1800))),
            clean("selling_mode" to "MADE_TO_ORDER", "lead_days" to "2", "daily_cap" to "10", "arrives_in_days" to "9",
                "details" to "Message on the cake, Na:me, message on the cake", "price_breaks" to "12+ 18, 6 = GHS 20").getOrThrow(),
        )
        assertEquals(Selling(SellingMode.PRE_ORDER, arrivesInDays = 14, depositPercent = 50), clean("selling_mode" to "PRE_ORDER", "arrives_in_days" to "14", "deposit_percent" to "50", "lead_days" to "3").getOrThrow())
        fun error(vararg p: Pair<String, String>) = clean(*p).exceptionOrNull()?.message
        assertEquals("Say when a pre-order arrives: in how many days, or the date.", error("selling_mode" to "PRE_ORDER"))
        assertEquals("Deposit is a percent, from 0 to 100.", error("selling_mode" to "PRE_ORDER", "arrives_in_days" to "3", "deposit_percent" to "120"))
        assertEquals("Ready in must be a whole number.", error("selling_mode" to "MADE_TO_ORDER", "lead_days" to "two"))
        assertEquals("A quantity price must be lower than the normal price.", error("price_breaks" to "6+ 30"))
        assertEquals("Bigger quantities can't cost more each.", error("price_breaks" to "6+ 18, 12+ 20"))
        assertEquals("A quantity price starts at 2 or more.", error("price_breaks" to "1+ 20"))
        assertEquals("Write quantity prices like \"6+ 20, 12+ 18\" (6 or more at 20 each).", error("price_breaks" to "lots cheaper"))
        assertEquals("Ask for up to 3 details per product.", error("details" to "a, b, c, d"))
    }
}
