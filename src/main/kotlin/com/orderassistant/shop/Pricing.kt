package com.orderassistant.shop

import com.orderassistant.domain.Variant

data class OrderLine(val product: ShopProduct, val variant: Variant, val qty: Int) {
    val unitPriceMinor: Long get() = product.priceMinor
    val lineTotalMinor: Long get() = unitPriceMinor * qty
}

data class Quote(val lines: List<OrderLine>, val zone: DeliveryZone) {
    val subtotalMinor: Long get() = lines.sumOf { it.lineTotalMinor }
    val deliveryFeeMinor: Long get() = zone.feeMinor
    val totalMinor: Long get() = subtotalMinor + deliveryFeeMinor
}

/** The only place totals are computed: unit prices and fees from the database, arithmetic in code (hard rule). */
object Pricing {
    fun quote(lines: List<OrderLine>, zone: DeliveryZone): Quote {
        require(lines.isNotEmpty()) { "An order needs at least one item" }
        require(lines.all { it.qty > 0 }) { "Quantities must be positive" }
        return Quote(lines, zone)
    }
}
