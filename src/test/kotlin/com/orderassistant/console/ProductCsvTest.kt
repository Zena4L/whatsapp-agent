package com.orderassistant.console

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProductCsvTest {

    @Test
    fun `reads the template, with lists, quotes and any column order`() {
        val result = ProductCsv.parse(
            "\uFEFFPrice,Name,Sizes,Colours,Stock\r\n" +
                "450,\"Air Max, the classic\",40;41,Black | White,5\r\n" +
                "\"1,200.50\",\"Bag \"\"XL\"\"\",,,\n",
        )
        assertEquals(emptyList<String>(), result.errors)
        val (a, b) = result.products
        assertEquals("Air Max, the classic", a.name)
        assertEquals(45000, a.priceMinor)
        assertEquals(listOf("Colour" to listOf("Black", "White"), "Size" to listOf("40", "41")), a.options)
        assertEquals(5, a.stock)
        assertEquals("Bag \"XL\"", b.name)
        assertEquals(120050, b.priceMinor)
        assertNull(b.stock, "a blank stock cell leaves the stock as it is")
        assertEquals(2, ProductCsv.parse(ProductCsv.TEMPLATE).products.size)
    }

    @Test
    fun `bad rows are skipped with a reason, good rows still load`() {
        val result = ProductCsv.parse("name,price,stock\n,10,1\nShoes,ten,1\nHat,20,-2\nScarf,15,3\n")
        assertEquals(listOf("Scarf"), result.products.map { it.name })
        assertEquals(3, result.errors.size)
        assertTrue(result.errors[1].contains("ten"), result.errors[1])
    }

    @Test
    fun `a file without name and price columns is refused`() {
        assertTrue(ProductCsv.parse("product,cost\nShoes,10\n").errors.single().contains("price"))
        assertTrue(ProductCsv.parse("").errors.isNotEmpty())
    }

    @Test
    fun `prices`() {
        assertEquals(9050, ProductCsv.parsePrice("GHS 90.50"))
        assertEquals(0, ProductCsv.parsePrice("0"))
        assertNull(ProductCsv.parsePrice("1.234"))
        assertNull(ProductCsv.parsePrice("abc"))
        assertNull(ProductCsv.parsePrice("1.2.3"))
        assertEquals(120000, ProductCsv.parsePrice("1,200"))
        assertEquals(5000, ProductCsv.parsePrice("GH₵ 50"))
        assertNull(ProductCsv.parsePrice("2 for 100"), "words around a number are not a price")
        assertNull(ProductCsv.parsePrice("1,20"))
        assertNull(ProductCsv.parsePrice("999999999"), "over the price ceiling")
    }

    @Test
    fun `any option can be a column named option colon name`() {
        val r = ProductCsv.parse("name,price,option: Length,Option: Texture\nBob wig,500,12 inch;14 inch,Straight|Body wave\n")
        assertEquals(listOf("Length" to listOf("12 inch", "14 inch"), "Texture" to listOf("Straight", "Body wave")), r.products.single().options)
    }
}
