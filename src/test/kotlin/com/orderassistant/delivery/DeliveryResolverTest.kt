package com.orderassistant.delivery

import com.orderassistant.domain.Business
import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.ShopContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/** P D.6, D.7: the shop's own areas first, then by bus (nationwide) or not served (specific locations). */
class DeliveryResolverTest {
    private val resolver = DeliveryResolver()
    private val osu = DeliveryZone(UUID.randomUUID(), "Osu", listOf("Oxford Street"), 2000)
    private val madina = DeliveryZone(UUID.randomUUID(), "Madina", emptyList(), 2500)
    private fun shop(rules: DeliveryRules) =
        ShopContext(Business(UUID.randomUUID(), "Shop", "PN"), null, null, emptyList(), listOf(osu, madina), rules)

    private val nationwide = DeliveryRules(DeliveryCoverage.NATIONWIDE, stationFeeMinor = 2000)
    private fun priced(said: String, rules: DeliveryRules = nationwide, pin: Pin? = null) =
        (resolver.resolve(said, shop(rules), pin) as DeliveryChoice.Priced).quote

    @Test
    fun `the shop's own area, also inside a longer address and by alias`() {
        assertEquals(osu.id, priced("Osu").zoneId)
        assertEquals(osu.id, priced("House 4, near the castle, Osu").zoneId)
        assertEquals(osu.id, priced("Oxford street").zoneId)
        val q = priced("House 4, near the castle, Osu")
        assertEquals(2000, q.feeMinor)
        assertFalse(q.byBus)
        assertEquals("House 4, near the castle, Osu", q.address, "the address is kept as written")
        assertEquals("Greater Accra", q.region)
    }

    @Test
    fun `a town that is one of the areas under another name`() {
        assertEquals(madina.id, priced("Medina Estates, near the market").zoneId)
    }

    @Test
    fun `anywhere else goes by bus for a nationwide shop, with the bus station fee`() {
        val q = priced("Adum, near Kejetia market, Kumasi")
        assertTrue(q.byBus)
        assertEquals(2000, q.feeMinor)
        assertNull(q.zoneId)
        assertEquals("Ashanti", q.region)
        assertEquals("Adum, near Kejetia market, Kumasi", q.address)

        // A place we can't find still goes by bus, in the customer's words.
        val unknown = priced("qwxzv village, by the big tree")
        assertTrue(unknown.byBus)
        assertNull(unknown.region)
        assertEquals("qwxzv village, by the big tree", unknown.address)
    }

    @Test
    fun `a specific-locations shop doesn't serve other places`() {
        val none = resolver.resolve("Takoradi market circle", shop(DeliveryRules.SPECIFIC_LOCATIONS)) as DeliveryChoice.NotServed
        assertEquals("Western", none.place?.region)
        assertEquals(osu.id, priced("Osu", DeliveryRules.SPECIFIC_LOCATIONS).zoneId)
    }

    @Test
    fun `nothing said is not an address`() {
        assertNull(resolver.resolve(null, shop(nationwide)))
        assertNull(resolver.resolve("  ", shop(nationwide)))
    }

    @Test
    fun `a pin is described by its name and nearest town, and kept on the quote`() {
        val pin = Pin(6.6885, -1.6244, name = "Adum")
        val said = resolver.describePin(pin)
        assertTrue(said.startsWith("Adum (near "), said)
        val q = priced(said, pin = pin)
        assertEquals("Ashanti", q.region)
        assertTrue(q.byBus)
        assertEquals(pin, q.pin)
        assertTrue(resolver.describePin(Pin(4.8982, -1.7603)).startsWith("Pin near "))
    }

    @Test
    fun `a station fee can't be negative`() {
        assertThrows<IllegalArgumentException> { DeliveryRules(DeliveryCoverage.NATIONWIDE, -1) }
    }
}
