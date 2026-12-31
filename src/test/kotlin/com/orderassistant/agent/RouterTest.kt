package com.orderassistant.agent

import com.orderassistant.delivery.DeliveryRules
import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

class RouterTest {
    private val biz = Business(UUID.randomUUID(), "Shop", "PN")
    private fun product(code: String, colours: List<String?>, sizes: List<String?>, stock: Int = 3): ShopProduct {
        val id = UUID.randomUUID()
        val variants = colours.flatMap { c -> sizes.map { s -> Variant(UUID.randomUUID(), biz.id, id, c, s, stock, 0) } }
        return ShopProduct(id, code, code, emptyList(), null, 10000, null, variants)
    }
    private val dress = product("DRS", listOf("red", "blue"), listOf("S", "M"))
    private val bag = product("BAG", listOf(null), listOf(null))
    private val shop = ShopContext(biz, null, null, listOf(dress, bag), listOf(DeliveryZone(UUID.randomUUID(), "Madina", listOf("madina junction"), 2500)))

    private fun order(vararg items: RequestedItem, location: String? = "Madina") = CustomerIntent(IntentType.PLACE_ORDER, items.toList(), location)
    private fun route(intent: CustomerIntent, confidence: Double = 0.9, facts: RoutingFacts = RoutingFacts()) = Router.route(intent, confidence, shop, facts)

    @Test
    fun `complete order is proposed`() {
        assertEquals(Route.PROPOSE_ORDER, route(order(RequestedItem("DRS", variant = "red", size = "M", qty = 2))).route)
        // No colours or sizes to ask about; the area is matched by alias.
        assertEquals(Route.PROPOSE_ORDER, route(order(RequestedItem("BAG"), location = "madina junction")).route)
    }

    @Test
    fun `missing details are asked one at a time, in order`() {
        assertEquals(Missing.Product(0, null), route(order()).missing)
        assertEquals(Missing.Product(0, "shoes"), route(order(RequestedItem(null, "shoes"))).missing)
        assertEquals(Missing.Colour(0, "DRS"), route(order(RequestedItem("DRS", size = "M"))).missing)
        assertEquals(Missing.Colour(0, "DRS"), route(order(RequestedItem("DRS", variant = "green", size = "M"))).missing)
        assertEquals(Missing.Size(0, "DRS"), route(order(RequestedItem("DRS", variant = "red"))).missing)
        assertEquals(Missing.Location, route(order(RequestedItem("DRS", variant = "red", size = "S"), location = null)).missing)
        // This shop only delivers to its listed areas: another town is answered, not asked again.
        assertEquals(Missing.NotServed("Kumasi, Ashanti"), route(order(RequestedItem("DRS", variant = "red", size = "S"), location = "Kumasi")).missing)
        // The second item is only asked about once the first is complete.
        assertEquals(Missing.Size(1, "DRS"), route(order(RequestedItem("DRS", variant = "red", size = "S"), RequestedItem("DRS", variant = "blue"))).missing)
    }

    @Test
    fun `not enough stock is a clarification, not a proposal`() {
        val r = route(order(RequestedItem("DRS", variant = "red", size = "M", qty = 4)))
        assertEquals(Route.CLARIFY, r.route)
        assertEquals(Missing.Stock(0, "DRS", "red", "M", 3), r.missing)
    }

    @Test
    fun `low confidence orders are not acted on`() {
        val r = route(order(RequestedItem("DRS", variant = "red", size = "M")), confidence = 0.2)
        assertEquals(Route.CLARIFY, r.route)
        assertEquals(Missing.Unclear, r.missing)
    }

    @Test
    fun `other intents`() {
        assertEquals(Route.ORDER_STATUS, route(CustomerIntent(IntentType.ORDER_STATUS)).route)
        assertEquals(Route.ANSWER_QUESTION, route(CustomerIntent(IntentType.ASK_QUESTION, listOf(RequestedItem("DRS")))).route)
        assertEquals(Route.GREET, route(CustomerIntent(IntentType.OTHER)).route)
        assertEquals(Route.HAND_OFF, route(CustomerIntent(IntentType.CHANGE_ORDER), facts = RoutingFacts(hasConfirmedOrder = true)).route)
        assertEquals(Route.HAND_OFF, route(order(), facts = RoutingFacts(wantsHuman = true)).route)
        assertEquals(Route.GREET, route(order(), facts = RoutingFacts(offTopic = true)).route)
    }

    @Test
    fun `each route has exactly one zero-cost action`() {
        for (r in Route.entries) {
            val a = TurnAnalysis(CustomerIntent(IntentType.OTHER), r, confidence = 1.0)
            val zero = listOf(Route.PROPOSE_ORDER, Route.CLARIFY, Route.ANSWER_QUESTION, Route.ORDER_STATUS, Route.HAND_OFF, Route.GREET)
                .count { ShopActions.cost(a, it) == 0.0 }
            assertEquals(if (r in setOf(Route.CONFIRM_ORDER, Route.CHANGE_ORDER)) 0 else 1, zero, "$r")
        }
    }

    @Test
    fun `nationwide shops price any town, and a shop with no delivery hands off`() {
        val nationwide = shop.copy(delivery = DeliveryRules.NATIONWIDE)
        val item = RequestedItem("DRS", variant = "red", size = "S")
        assertEquals(Route.PROPOSE_ORDER, Router.route(order(item, location = "Takoradi"), 0.9, nationwide, RoutingFacts()).route)
        assertEquals(Route.PROPOSE_ORDER, Router.route(order(item, location = "a village nobody knows"), 0.9, nationwide, RoutingFacts()).route)
        assertEquals(Missing.Location, Router.route(order(item, location = null), 0.9, nationwide, RoutingFacts()).missing)

        val nowhere = shop.copy(zones = emptyList())
        val r = Router.route(order(item, location = "Osu"), 0.9, nowhere, RoutingFacts())
        assertEquals(Route.HAND_OFF, r.route)
    }

    @Test
    fun `a short place answer is taken without the LLM only when it is a known place`() {
        val draft = order(RequestedItem("DRS", variant = "red", size = "S"), location = null)
        val nationwide = shop.copy(delivery = DeliveryRules.NATIONWIDE)
        assertEquals("Takoradi", Drafts.answerAsked(draft, Asked(Field.LOCATION), "Takoradi", nationwide)!!.deliveryLocation)
        assertNull(Drafts.answerAsked(draft, Asked(Field.LOCATION), "make it blue", nationwide))
        val address = "House 12, near the post office, Asafo, Kumasi"
        assertEquals(address, Drafts.answerAsked(draft, Asked(Field.LOCATION), address, nationwide)!!.deliveryLocation, "full addresses fit")
    }

    @Test
    fun `list picks and short answers fill the draft`() {
        val draft = order(RequestedItem("DRS", variant = null, size = null), location = null)
        val withColour = Drafts.applyPick(draft, ListPick(Field.COLOUR, 0, "red"))
        assertEquals("red", withColour.items[0].variant)
        assertEquals("M", Drafts.answerAsked(withColour, Asked(Field.SIZE), "medium", shop)!!.items[0].size)
        // The address is kept as written (the trailing full stop dropped); the area fee is found from it later.
        assertEquals("madina junction", Drafts.answerAsked(withColour, Asked(Field.LOCATION), "madina junction.", shop)!!.deliveryLocation)
        assertNull(Drafts.answerAsked(withColour, Asked(Field.SIZE), "the one my sister had last week", shop))
    }

    @Test
    fun `merge keeps the draft for greetings and questions, and fills loose details`() {
        val draft = order(RequestedItem("DRS", variant = "red", size = null), location = "Madina")
        assertEquals(IntentType.OTHER, Drafts.merge(draft, CustomerIntent(IntentType.OTHER)).intent)
        assertEquals(IntentType.ASK_QUESTION, Drafts.merge(draft, CustomerIntent(IntentType.ASK_QUESTION)).intent)
        val filled = Drafts.merge(draft, CustomerIntent(IntentType.OTHER, listOf(RequestedItem(null, "M", size = "M"))))
        assertEquals("M", filled.items.single().size)
        assertEquals("Madina", filled.deliveryLocation)
        val replaced = Drafts.merge(draft, CustomerIntent(IntentType.CHANGE_ORDER, listOf(RequestedItem("BAG"))))
        assertEquals("BAG", replaced.items.single().productId)
        assertEquals("Madina", replaced.deliveryLocation)
    }

    @Test
    fun `button and list ids round-trip`() {
        val id = UUID.randomUUID()
        assertEquals(ButtonPress(ButtonPress.Kind.CONFIRM, id), ButtonPress.parse(ButtonPress.id(ButtonPress.Kind.CONFIRM, id)))
        assertNull(ButtonPress.parse("confirm:not-a-uuid"))
        assertEquals(ListPick(Field.LOCATION, 0, "East Legon"), ListPick.parse(ListPick.id(Field.LOCATION, 0, "East Legon")))
        assertNull(ListPick.parse("pick:NOPE:0:x"))
    }
}
