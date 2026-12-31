package com.orderassistant.intent

import com.orderassistant.catalog.Catalog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path

class CatalogResolverTest {
    private val catalog = Catalog.load(Path.of("eval/catalog.json"))
    private val resolver = CatalogResolver()
    private fun p(id: String) = catalog.product(id)!!

    @Test
    fun `letter sizes from words`() {
        val tee = p("TSH-PLN")
        assertEquals("L", resolver.resolveValue("large", tee))
        assertEquals("XL", resolver.resolveValue("extra large", tee))
        assertEquals("XL", resolver.resolveValue("size extra large", tee))
        assertEquals("XXL", resolver.resolveValue("double extra large", tee))
        assertEquals("M", resolver.resolveValue("Medium", tee))
        assertEquals("M", resolver.resolveValue("m", tee))
    }

    @Test
    fun `number sizes from words and digits`() {
        val shoe = p("SNK-AIR")
        assertEquals("42", resolver.resolveValue("forty two", shoe))
        assertEquals("42", resolver.resolveValue("size 42", shoe))
        assertEquals("40", resolver.resolveValue("forty", shoe))
        assertEquals("39", resolver.resolveValue("Size thirty-nine", p("SND-LEA")))
    }

    @Test
    fun `inch sizes`() {
        val wig = p("WIG-BOB")
        assertEquals("12 inch", resolver.resolveValue("twelve inch", wig))
        assertEquals("12 inch", resolver.resolveValue("12 inches", wig))
        assertEquals("14 inch", resolver.resolveValue("14\"", wig))
    }

    @Test
    fun `unknown size is kept as said`() {
        assertEquals("47", resolver.resolveValue("47", p("SNK-AIR")))
    }

    @Test
    fun `string nulls become real nulls and spellings follow the catalog`() {
        val intent = CustomerIntent(
            IntentType.CHANGE_ORDER, listOf(RequestedItem("DRS-MAXI", "dress", listOf("Blue"), "null", 1)),
            "null", "None", emptyList(), 0.8,
        )
        val r = resolver.resolve(intent, catalog)
        assertNull(r.items[0].size)
        assertEquals(listOf("blue"), r.items[0].options)
        assertNull(r.deliveryLocation)
        assertNull(r.deliveryTime)
    }

    @Test
    fun `delivery area uses catalog spelling`() {
        val intent = CustomerIntent(IntentType.PLACE_ORDER, emptyList(), "east legon", null, emptyList(), 0.8)
        assertEquals("East Legon", resolver.resolve(intent, catalog).deliveryLocation)
    }
}
