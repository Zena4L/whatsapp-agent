package com.orderassistant.console

import com.orderassistant.shop.ProductOption
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals

class ProductOptionsTest {

    private fun error(raw: List<Pair<String, List<String>>>) = ProductOptions.clean(raw).exceptionOrNull()?.message

    @Test
    fun `any option names are kept in order, blank rows dropped and choices tidied`() {
        val cleaned = ProductOptions.clean(
            listOf("Length" to listOf(" 12 inch", "14 inch", "12 INCH", ""), "" to emptyList(), "Tex:ture|" to listOf("body wave", "straight")),
        ).getOrThrow()
        assertEquals(listOf(ProductOption("Length", listOf("12 inch", "14 inch")), ProductOption("Tex ture", listOf("body wave", "straight"))), cleaned)
    }

    @Test
    fun `a product may have no options`() {
        assertEquals(emptyList<ProductOption>(), ProductOptions.clean(listOf("" to emptyList())).getOrThrow())
    }

    @Test
    fun `mistakes are explained`() {
        assertEquals("Give each option a name, such as Colour or Size.", error(listOf("" to listOf("red"))))
        assertEquals("Add at least one choice for Colour.", error(listOf("Colour" to listOf(" "))))
        assertEquals("Each option needs a different name.", error(listOf("Colour" to listOf("red"), "colour" to listOf("blue"))))
        assertEquals("A product can have up to 3 options.", error((1..4).map { "O$it" to listOf("a") }))
        assertEquals("Size can have up to 30 choices.", error(listOf("Size" to (1..31).map { "$it" })))
        assertEquals("That makes 343 combinations; keep it to 300 or fewer.", error((1..3).map { "O$it" to (1..7).map { v -> "v$v" } }))
    }
}
