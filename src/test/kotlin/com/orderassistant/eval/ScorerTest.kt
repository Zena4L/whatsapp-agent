package com.orderassistant.eval

import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScorerTest {

    private val twoSneakers = Expected(
        intent = IntentType.PLACE_ORDER,
        items = listOf(ExpectedItem("SNK-AIR", "black", "42", 2)),
        delivery = ExpectedDelivery("Madina", "Saturday"),
    )

    private fun intent(vararg items: RequestedItem, type: IntentType = IntentType.PLACE_ORDER, loc: String? = "Madina") =
        CustomerIntent(type, items.toList(), loc, null, emptyList(), 0.9)

    private fun item(id: String?, variant: String?, size: String?, qty: Int) = RequestedItem(id, "x", listOfNotNull(variant), size, qty)

    @Test
    fun `exact match is order-correct`() {
        val s = Scorer.score(twoSneakers, intent(item("SNK-AIR", "Black", "size 42", 2)))
        assertTrue(s.orderCorrect)
        assertEquals(FieldCount(1, 1), s.fields["item.size"])
        assertEquals(FieldCount(1, 1), s.fields["delivery.location"])
    }

    @Test
    fun `wrong quantity fails the order but keeps other fields`() {
        val s = Scorer.score(twoSneakers, intent(item("SNK-AIR", "black", "42", 1)))
        assertFalse(s.orderCorrect)
        assertEquals(FieldCount(0, 1), s.fields["item.qty"])
        assertEquals(FieldCount(1, 1), s.fields["item.variant"])
    }

    @Test
    fun `extra item fails the order and counts against product`() {
        val s = Scorer.score(twoSneakers, intent(item("SNK-AIR", "black", "42", 2), item("TSH-PLN", "white", "L", 1)))
        assertFalse(s.orderCorrect)
        assertEquals(FieldCount(1, 2), s.fields["item.product"])
    }

    @Test
    fun `missing item fails the order`() {
        val exp = twoSneakers.copy(items = twoSneakers.items + ExpectedItem("TSH-PLN", "white", "L", 3))
        val s = Scorer.score(exp, intent(item("SNK-AIR", "black", "42", 2)))
        assertFalse(s.orderCorrect)
        assertEquals(FieldCount(1, 2), s.fields["item.product"])
    }

    @Test
    fun `item order does not matter and same product items pair by best fit`() {
        val exp = Expected(
            IntentType.PLACE_ORDER,
            listOf(ExpectedItem("SNK-AIR", "white", "40", 1), ExpectedItem("SNK-AIR", "red", "41", 2)),
        )
        val s = Scorer.score(exp, intent(item("SNK-AIR", "red", "41", 2), item("SNK-AIR", "white", "40", 1), loc = null))
        assertTrue(s.orderCorrect)
    }

    @Test
    fun `wrong intent is never order-correct`() {
        val s = Scorer.score(twoSneakers, intent(item("SNK-AIR", "black", "42", 2), type = IntentType.ASK_QUESTION))
        assertFalse(s.intentCorrect)
        assertFalse(s.orderCorrect)
    }

    @Test
    fun `questions are judged on intent only`() {
        val exp = Expected(IntentType.ASK_QUESTION)
        val s = Scorer.score(exp, intent(item("BAG-TOTE", "cream", null, 1), type = IntentType.ASK_QUESTION, loc = null))
        assertTrue(s.orderCorrect)
        assertNull(s.fields["item.product"])
    }

    @Test
    fun `null expected size must stay null`() {
        val exp = Expected(IntentType.PLACE_ORDER, listOf(ExpectedItem("SND-LEA", "black", null, 1)))
        assertTrue(Scorer.score(exp, intent(item("SND-LEA", "black", null, 1), loc = null)).orderCorrect)
        assertFalse(Scorer.score(exp, intent(item("SND-LEA", "black", "40", 1), loc = null)).orderCorrect)
    }

    @Test
    fun `failed extraction scores zero with full totals`() {
        val s = Scorer.score(twoSneakers, null)
        assertFalse(s.orderCorrect)
        assertEquals(FieldCount(0, 1), s.fields["item.qty"])
        assertEquals(FieldCount(0, 1), s.fields["delivery.location"])
    }

    @Test
    fun `size and location normalisation`() {
        assertEquals("m", Scorer.normSize("Medium"))
        assertEquals("xl", Scorer.normSize("extra large"))
        assertEquals("42", Scorer.normSize("Size 42"))
        assertEquals("12inch", Scorer.normSize("12 inches"))
        assertEquals("12inch", Scorer.normSize("12\""))
        assertEquals("xxl", Scorer.normSize("2 XL"))
        assertEquals("xxl", Scorer.normSize("double XL"))
        assertEquals("xxl", Scorer.normSize("double extra large"))
        assertTrue(Scorer.locationMatches("East Legon", "east legon, near the mall"))
        assertFalse(Scorer.locationMatches("Madina", "Kasoa"))
        assertFalse(Scorer.locationMatches("Madina", null))
        assertFalse(Scorer.locationMatches("Madina", "na"))
        assertTrue(Scorer.locationMatches("Madina", "Madina"))
    }

    @Test
    fun `a size the model listed among the options still counts as the size`() {
        val s = Scorer.score(twoSneakers, intent(RequestedItem("SNK-AIR", "x", listOf("black", "forty two"), null, 2)))
        assertTrue(s.orderCorrect)
        val extra = Scorer.score(twoSneakers, intent(RequestedItem("SNK-AIR", "x", listOf("black", "white"), "42", 2)))
        assertEquals(false, extra.orderCorrect, "two colours for one item is wrong")
    }
}
