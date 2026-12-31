package com.orderassistant.intent

import com.orderassistant.catalog.Catalog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class ConfidenceScorerTest {
    private val catalog = Catalog.load(Path.of("eval/catalog.json"))
    private val scorer = ConfidenceScorer()

    private fun order(vararg items: RequestedItem, self: Double = 0.9, type: IntentType = IntentType.PLACE_ORDER) =
        CustomerIntent(type, items.toList(), "Madina", null, emptyList(), self)

    @Test
    fun `complete catalog order keeps the self rating`() {
        assertEquals(0.9, scorer.score(order(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), catalog), 1e-9)
    }

    @Test
    fun `unknown product halves confidence`() {
        assertEquals(0.45, scorer.score(order(RequestedItem("NOPE", "jacket", listOf("black"), "42", 1)), catalog), 1e-9)
    }

    @Test
    fun `size not in catalog lowers confidence`() {
        assertEquals(0.9 * 0.7, scorer.score(order(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "47", 1)), catalog), 1e-9)
    }

    @Test
    fun `missing required size lowers confidence for new orders only`() {
        val item = RequestedItem("SND-LEA", "sandals", listOf("black"), null, 1)
        assertEquals(0.9 * 0.85, scorer.score(order(item), catalog), 1e-9)
        assertEquals(0.9, scorer.score(order(item, type = IntentType.CHANGE_ORDER), catalog), 1e-9)
    }

    @Test
    fun `order with no items is low confidence`() {
        assertTrue(scorer.score(order(), catalog) < 0.6)
    }

    @Test
    fun `self rating is clamped`() {
        assertEquals(1.0, scorer.score(order(RequestedItem("BAG-TOTE", "bag", listOf("brown"), null, 1), self = 3.0), catalog), 1e-9)
    }
}
