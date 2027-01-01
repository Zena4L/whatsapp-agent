package com.orderassistant.site

import com.orderassistant.billing.BillingProperties
import com.orderassistant.billing.PlanCode
import com.orderassistant.billing.PlanSpec
import com.orderassistant.billing.Plans
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** P9.5: the landing page's pricing wording comes from the billing config. */
class PricingViewTest {
    private val props = BillingProperties(
        plans = mapOf(
            PlanCode.TRIAL to PlanSpec("Free trial", 0, 100, true, 14),
            PlanCode.STARTER to PlanSpec("Starter", 9900, 600, false, 30),
            PlanCode.BUSINESS to PlanSpec("Business", 24900, 2000, true, 30),
            PlanCode.PRO to PlanSpec("Pro", 79900, 6000, true, 30),
        ),
    )
    private val pricing = PricingView.of(Plans(props), props)

    @Test
    fun `three paid plans with their prices and replies, cheapest first`() {
        assertEquals(listOf("Starter", "Business", "Pro"), pricing.cards.map { it.name })
        assertEquals(listOf("GHS 99", "GHS 249", "GHS 799"), pricing.cards.map { it.price })
        assertEquals(listOf("600 AI replies a month", "2,000 AI replies a month", "6,000 AI replies a month"), pricing.cards.map { it.replies })
    }

    @Test
    fun `voice notes are marked per plan, and the first plan with voice is highlighted`() {
        val (starter, business, pro) = pricing.cards
        assertEquals("No voice notes (customers are asked to type)", starter.features.last())
        assertEquals("Listens to voice notes", business.features.last())
        assertEquals(listOf(false, true, false), pricing.cards.map { it.highlight })
        assertEquals("Voice notes included", business.tag)
        assertNull(pro.tag)
    }

    @Test
    fun `trial and top-up lines`() {
        assertEquals("Start with a free 14-day trial: 100 AI replies, voice notes included. No payment needed to try it.", pricing.trial)
        assertEquals("Need more in a busy month? Top up GHS 50 for 300 more replies, kept until your plan ends.", pricing.topUp)
    }
}
