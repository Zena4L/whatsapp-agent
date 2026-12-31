package com.orderassistant.shop

import com.orderassistant.delivery.DeliveryQuote
import com.orderassistant.domain.Variant

data class OrderLine(val product: ShopProduct, val variant: Variant, val qty: Int) {
    val unitPriceMinor: Long get() = product.priceMinor
    val lineTotalMinor: Long get() = unitPriceMinor * qty
}

data class Quote(val lines: List<OrderLine>, val delivery: DeliveryQuote) {
    val subtotalMinor: Long get() = lines.sumOf { it.lineTotalMinor }
    /** The area fee, or for a bus delivery the fee to the bus station (the bus fare is paid on arrival, not here). */
    val deliveryFeeMinor: Long get() = delivery.feeMinor
    val totalMinor: Long get() = subtotalMinor + deliveryFeeMinor
}

/** The only place totals are computed: unit prices and fees from the database, arithmetic in code (hard rule). */
object Pricing {
    fun quote(lines: List<OrderLine>, delivery: DeliveryQuote): Quote {
        require(lines.isNotEmpty()) { "An order needs at least one item" }
        require(lines.all { it.qty > 0 }) { "Quantities must be positive" }
        require(delivery.feeMinor >= 0) { "Delivery fee can't be negative" }
        return Quote(lines, delivery)
    }
}
