package com.orderassistant.agent

import com.orderassistant.console.RulesForm
import com.orderassistant.delivery.DeliveryQuote
import com.orderassistant.domain.Business
import com.orderassistant.domain.OrderStatus
import com.orderassistant.domain.Variant
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.shop.AwayMode
import com.orderassistant.shop.DayHours
import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.Fulfilment
import com.orderassistant.shop.Haggling
import com.orderassistant.shop.PriceBreak
import com.orderassistant.shop.OpenHours
import com.orderassistant.shop.OrderLine
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.PaymentRules
import com.orderassistant.shop.Pricing
import com.orderassistant.shop.Selling
import com.orderassistant.shop.SellingMode
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
import com.orderassistant.shop.ShopRules
import com.orderassistant.shop.Slots
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Phase C.4: the seller's shop rules, applied in code. "Now" is Monday 4 Jan 2027 at 11:00 Ghana time. */
class ShopRulesTest {
    private val biz = Business(UUID.randomUUID(), "Ama's Closet", "PN")
    private val monday: LocalDate = LocalDate.of(2027, 1, 4)
    private val now: Instant = Slots.instant(monday.atTime(11, 0))

    private fun product(code: String, price: Long, mode: SellingMode = SellingMode.STOCK, deposit: Int = 0): ShopProduct {
        val id = UUID.randomUUID()
        return ShopProduct(id, code, code, emptyList(), null, price, null, listOf(Variant(UUID.randomUUID(), biz.id, id, listOf("red"), 5, 0)),
            listOf("Colour"), Selling(mode, arrivesInDays = if (mode == SellingMode.PRE_ORDER) 14 else null, depositPercent = deposit))
    }

    private val dress = product("DRESS", 10000)
    private val wig = product("WIG", 50000, SellingMode.PRE_ORDER, deposit = 50)
    private val weekdays = (1..5).map { DayHours(it, "09:00", "18:00") }
    private val shop = ShopContext(biz, null, null, listOf(dress, wig), listOf(DeliveryZone(UUID.randomUUID(), "Madina", emptyList(), 2500)), hours = weekdays, now = now)

    private fun order(qty: Int = 1, location: String? = "Madina") = CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRESS", options = listOf("red"), qty = qty)), location)
    private fun rules(r: ShopRules) = shop.copy(rules = r)
    private val evening: Instant = Slots.instant(monday.atTime(19, 0))

    @Test
    fun `opening hours say whether the shop is open and when it opens next`() {
        assertTrue(OpenHours.isOpen(weekdays, now))
        assertFalse(OpenHours.isOpen(weekdays, evening))
        assertEquals(monday.plusDays(1).atTime(9, 0), OpenHours.nextOpening(weekdays, evening))
        // Friday evening: next is Monday.
        assertEquals(monday.plusDays(7).atTime(9, 0), OpenHours.nextOpening(weekdays, Slots.instant(monday.plusDays(4).atTime(20, 0))))
        assertTrue(OpenHours.isOpen(emptyList(), evening), "no hours set: always open")
    }

    @Test
    fun `outside opening hours the shop's away rule decides`() {
        val closed = shop.copy(now = evening)
        assertEquals(Route.PROPOSE_ORDER, Router.route(order(), 1.0, closed, RoutingFacts()).route, "taking orders by default")
        val away = Router.route(order(), 1.0, closed.copy(rules = ShopRules(away = AwayMode.AWAY_MESSAGE)), RoutingFacts())
        assertEquals(Route.GREET, away.route)
        assertTrue(away.away)
        val handOff = Router.route(order(), 1.0, closed.copy(rules = ShopRules(away = AwayMode.HAND_OFF)), RoutingFacts())
        assertEquals(Route.HAND_OFF, handOff.route)
        assertEquals("Message outside opening hours", handOff.handOffReason)
        assertEquals(Route.PROPOSE_ORDER, Router.route(order(), 1.0, rules(ShopRules(away = AwayMode.AWAY_MESSAGE)), RoutingFacts()).route, "open now")

        val composer = ReplyComposer(closed)
        assertEquals("Thanks for your message! Ama's Closet is closed right now. We open again tomorrow at 09:00. We'll reply when we're back.", composer.away().content)
        assertEquals("Back at 9!", ReplyComposer(closed.copy(rules = ShopRules(awayMessage = "Back at 9!"))).away().content)
        assertEquals("I've passed your message to Ama's Closet. We're closed now and open again tomorrow at 09:00. They will reply to you here soon.", composer.handOff().content)
    }

    @Test
    fun `hand-off words and big orders go to the seller`() {
        val r = ShopRules(handOffWords = listOf("refund", "spoilt"), handOffAboveMinor = 30000)
        assertEquals("refund", r.handOffWordIn("I want a REFUND please"))
        assertNull(r.handOffWordIn("refunded? no, refundable"), "whole words only")
        assertEquals("Customer wrote \"refund\"", Router.route(order(), 1.0, rules(r), RoutingFacts(handOffWord = "refund")).handOffReason)
        val big = Router.route(order(qty = 3), 1.0, rules(r), RoutingFacts())
        assertEquals(Route.HAND_OFF, big.route)
        assertEquals("Order of GHS 300 (you check orders from GHS 300)", big.handOffReason)
        assertEquals(Route.PROPOSE_ORDER, Router.route(order(qty = 2), 1.0, rules(r), RoutingFacts()).route)
    }

    @Test
    fun `a minimum order is asked for before the address`() {
        val min = rules(ShopRules(minimumOrderMinor = 25000))
        val missing = Router.firstMissing(order(location = null), min)
        assertEquals(Missing.BelowMinimum(25000, 10000, 1), missing)
        val asked = ReplyComposer(min).clarify(missing!!)
        assertEquals("Our minimum order is GHS 250, and your items come to GHS 100. What else would you like to add?", asked.reply.content)
        assertEquals(Asked(Field.PRODUCT, 1), asked.asked)
        assertEquals(Missing.Location, Router.firstMissing(order(qty = 3, location = null), min))
        assertTrue(25000L in min.knownAmountsMinor(), "the minimum can be said by the answer prompt")
    }

    @Test
    fun `a shop with delivery and pickup asks which, and pickup needs no address`() {
        val both = rules(ShopRules(fulfilment = Fulfilment.BOTH, pickupAddress = "Oxford Street, Osu"))
        val o = order(location = null)
        assertEquals(Missing.Fulfilment, Router.firstMissing(o, both))
        assertEquals(true, Drafts.pickupAnswer("PICKUP"))
        assertEquals(true, Drafts.pickupAnswer("I'll pick it up myself"))
        assertEquals(false, Drafts.pickupAnswer("please deliver"))
        assertNull(Drafts.pickupAnswer("Madina"))
        assertNull(Router.firstMissing(o, both, pickup = true))
        assertEquals(Missing.Location, Router.firstMissing(o, both, pickup = false))

        assertEquals(true, Router.settlePickup(null, order(location = "I will pick it up"), both))
        assertEquals(false, Router.settlePickup(null, order(location = "Madina"), both))
        assertEquals(true, Router.settlePickup(null, o, rules(ShopRules(fulfilment = Fulfilment.PICKUP, pickupAddress = "Osu"))))
        assertNull(Router.settlePickup(true, o, shop), "a delivery-only shop never picks up")
        assertFalse(Router.needsAddress(o, both, com.orderassistant.shop.Booking(), true))
        assertTrue(Router.picksUp(o, both, com.orderassistant.shop.Booking(), true))

        val list = ReplyComposer(both).clarify(Missing.Fulfilment)
        assertEquals(Asked(Field.FULFIL), list.asked)
        assertTrue(list.reply.content.startsWith("Would you like it delivered, or will you pick it up at Ama's Closet, Oxford Street, Osu?"), list.reply.content)
    }

    @Test
    fun `the shop's deposit is a percent of the items, beside a pre-order's own`() {
        val line = OrderLine(dress, dress.variants[0], 3)
        assertEquals(9000, Pricing.quote(listOf(line), DeliveryQuote("Madina", 2500), 30).depositMinor)
        assertEquals(25000 + 3334, Pricing.quote(listOf(line.copy(qty = 1, unitPriceMinor = 11111), OrderLine(wig, wig.variants[0], 1)), DeliveryQuote("Madina", 2500), 30).depositMinor)
    }

    private fun view(pickup: Boolean = false, deposit: Long = 0) = OrderView(
        UUID.randomUUID(), OrderStatus.CONFIRMED, if (pickup) null else "Madina", null, if (pickup) 0 else 2500, if (pickup) 10000 else 12500,
        false, now, listOf(OrderLineView("Dress", "red", 1, 10000, dress.id)), deposit, pickup = pickup,
    )

    @Test
    fun `the confirmation says how to pay, and pickup orders where to collect`() {
        val pay = PaymentRules(momoNetwork = "MTN", momoNumber = "0241234567", momoName = "Ama Mensah", payOnDelivery = true)
        val r = ShopRules(payment = pay, fulfilment = Fulfilment.BOTH, pickupAddress = "Oxford Street, Osu")
        val text = ReplyComposer(rules(r)).confirmResult(com.orderassistant.shop.ConfirmResult.Confirmed(view())).content
        assertEquals("Your order is confirmed ✅ Total: GHS 125. You can pay by MTN MoMo to 0241234567 (Ama Mensah), or pay on delivery. Thank you!", text)
        val collect = ReplyComposer(rules(r)).confirmResult(com.orderassistant.shop.ConfirmResult.Confirmed(view(pickup = true, deposit = 3000))).content
        assertEquals("Your order is confirmed ✅ Total: GHS 100. Collect it at Ama's Closet, Oxford Street, Osu. Please pay the deposit of GHS 30 first, by MTN MoMo to 0241234567 (Ama Mensah), or pay when you come. Thank you!", collect)
        // Nothing set: the old promise.
        assertTrue(ReplyComposer(shop).confirmResult(com.orderassistant.shop.ConfirmResult.Confirmed(view())).content.endsWith("Ama's Closet will send you payment details shortly. Thank you!"))
        // Closed and still taking orders: say when it'll be handled.
        assertTrue(ReplyComposer(shop.copy(now = evening)).confirmResult(com.orderassistant.shop.ConfirmResult.Confirmed(view())).content
            .contains("We're closed now; we'll handle your order when we open, tomorrow at 09:00."))
    }

    @Test
    fun `the proposal shows pickup and the cut-off`() {
        val r = ShopRules(fulfilment = Fulfilment.PICKUP, pickupAddress = "Oxford Street, Osu", cutOff = "10:00")
        val text = ReplyComposer(rules(r)).proposal(view(pickup = true)).content
        assertTrue(text.contains("Pickup: Ama's Closet, Oxford Street, Osu\nTotal: GHS 100"), text)
        assertTrue(text.contains("Orders confirmed after 10:00 are ready the next day, so yours will be ready for pickup on Tue 5 Jan."), text)
        val early = ReplyComposer(rules(ShopRules(cutOff = "12:00"))).proposal(view()).content
        assertTrue(early.contains("Orders confirmed before 12:00 go out the same day."), early)
        assertTrue(ReplyComposer(rules(ShopRules(cutOff = "12:00"))).autoConfirmed(view()).content.contains("Your order is confirmed ✅"))
    }

    @Test
    fun `asking for a lower price is read in code, and how much is not haggling (Phase C_8)`() {
        listOf(
            "last price?", "What's your best price", "how much last", "any discount?", "Discount?", "please reduce the price",
            "can you come down small", "reduce it for me", "it's too expensive", "make it cheaper", "do it for 200",
            "do me small", "I want 2, last price", "Please reduce am",
        ).forEach { assertTrue(PriceHaggle.isAsk(it), it) }
        listOf(
            "how much is the dress?", "what's the price?", "reduce it to 1", "drop it at Madina", "I want the cheaper one",
            "is it the same price in red?", "lower heel or high?", "come down to the shop tomorrow",
        ).forEach { assertFalse(PriceHaggle.isAsk(it), it) }
    }

    @Test
    fun `last price gets a fixed-price reply or goes to the seller, as the shop chose (Phase C_8)`() {
        val fixed = Router.route(order(), 1.0, shop, RoutingFacts(haggle = true))
        assertEquals(Route.GREET, fixed.route)
        assertTrue(fixed.haggle)
        val seller = Router.route(order(), 1.0, rules(ShopRules(haggling = Haggling.HAND_OFF)), RoutingFacts(haggle = true))
        assertEquals(Route.HAND_OFF, seller.route)
        assertEquals("Asked for a lower price", seller.handOffReason)
        assertFalse(Router.route(order(), 1.0, shop, RoutingFacts()).haggle)

        val plain = ReplyComposer(shop).fixedPrice(dress).content
        assertEquals("Sorry, our prices are fixed, so that's already our best price. Would you like to go ahead?", plain)
        val bulk = dress.copy(selling = dress.selling.copy(priceBreaks = listOf(PriceBreak(6, 8000), PriceBreak(12, 7000))))
        val deals = ReplyComposer(shop).fixedPrice(bulk).content
        assertEquals("Sorry, our prices are fixed, so that's already our best price. For DRESS: Buy 6 or more and pay GHS 80 each. " +
            "Buy 12 or more and pay GHS 70 each. Would you like to go ahead?", deals)
        assertTrue(PriceClaimGuardRail(shop.copy(products = listOf(bulk, wig))).check(deals).isValid, "every amount is from the database")
    }

    @Test
    fun `the settings form is checked before it is saved`() {
        val ok = mapOf(
            "away" to "AWAY_MESSAGE", "away_message" to "Closed!", "minimum" to "50", "cut_off" to "10:00", "auto_confirm_below" to "40",
            "hand_off_words" to "refund, complaint", "hand_off_above" to "2000", "max_same_question" to "3", "fulfilment" to "BOTH",
            "pickup_address" to "Osu", "momo_network" to "MTN", "momo_number" to "024 123 4567", "momo_name" to "Ama", "pay_on_delivery" to "1",
            "deposit_percent" to "20",
        )
        val r = RulesForm.parse(ok).getOrThrow()
        assertEquals(ShopRules(
            away = AwayMode.AWAY_MESSAGE, awayMessage = "Closed!", minimumOrderMinor = 5000, cutOff = "10:00", autoConfirmBelowMinor = 4000,
            handOffWords = listOf("refund", "complaint"), handOffAboveMinor = 200000, maxSameQuestion = 3, fulfilment = Fulfilment.BOTH, pickupAddress = "Osu",
            payment = PaymentRules("MTN", "0241234567", "Ama", payOnDelivery = true, depositPercent = 20),
        ), r)
        assertEquals(r, RulesForm.parse(RulesForm.of(r) { (it / 100).toString() }.let { f ->
            mapOf("away" to f.away, "away_message" to f.awayMessage, "minimum" to f.minimum, "cut_off" to f.cutOff, "auto_confirm_below" to f.autoConfirmBelow,
                "hand_off_words" to f.handOffWords, "hand_off_above" to f.handOffAbove, "max_same_question" to f.maxSameQuestion, "fulfilment" to f.fulfilment,
                "pickup_address" to f.pickupAddress, "momo_network" to f.momoNetwork, "momo_number" to f.momoNumber, "momo_name" to f.momoName,
                "pay_on_delivery" to "1", "deposit_percent" to f.depositPercent)
        }).getOrThrow(), "the form fills back in to the same rules")
        fun error(vararg change: Pair<String, String>) = RulesForm.parse(ok + change.toMap()).exceptionOrNull()?.message
        assertEquals("Give the pickup address customers come to.", error("pickup_address" to ""))
        assertEquals("The MoMo number must be a phone number, like 024 123 4567.", error("momo_number" to "call me"))
        assertEquals("Minimum order must be an amount, like 100.", error("minimum" to "lots"))
        assertEquals("Orders you check yourself can't be ones confirmed without asking.", error("auto_confirm_below" to "3000"))
        assertEquals("Ask the same question 1 to 5 times before passing the chat to you.", error("max_same_question" to "9"))
        assertEquals(Haggling.FIXED, r.haggling, "no choice posted means fixed prices")
        assertEquals(Haggling.HAND_OFF, RulesForm.parse(ok + ("haggling" to "HAND_OFF")).getOrThrow().haggling)
        assertEquals("Choose what happens when a customer asks for a lower price.", error("haggling" to "HALF_PRICE"))
    }
}
