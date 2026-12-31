package com.orderassistant.shop

import com.orderassistant.delivery.DeliveryQuote
import com.orderassistant.domain.Variant

/**
 * One priced line. [unitPriceMinor] is the product's price for the quantity of it in the whole order (quantity
 * prices, Phase C.2), set by [Pricing.lines]; [details] are the customer's own words for its custom details.
 */
data class OrderLine(
    val product: ShopProduct,
    val variant: Variant,
    val qty: Int,
    val unitPriceMinor: Long = product.priceMinor,
    val details: List<LineDetail> = emptyList(),
) {
    val lineTotalMinor: Long get() = unitPriceMinor * qty

    /** The part of this line paid up front: a pre-order's deposit, rounded up to the next whole unit (pesewa). */
    val depositMinor: Long get() {
        val percent = if (product.mode == SellingMode.PRE_ORDER) product.selling.depositPercent else 0
        return (lineTotalMinor * percent + 99) / 100
    }
}

data class Quote(val lines: List<OrderLine>, val delivery: DeliveryQuote, val shopDepositPercent: Int = 0) {
    val subtotalMinor: Long get() = lines.sumOf { it.lineTotalMinor }
    /** The area fee, or for a bus delivery the fee to the bus station (the bus fare is paid on arrival, not here). */
    val deliveryFeeMinor: Long get() = delivery.feeMinor
    val totalMinor: Long get() = subtotalMinor + deliveryFeeMinor
    /**
     * What the customer pays first: the pre-order deposits, plus the shop's deposit percent (Phase C.4) of the other
     * items, rounded up to the pesewa. Delivery is not part of a deposit.
     */
    val depositMinor: Long get() {
        val others = lines.filter { it.product.mode != SellingMode.PRE_ORDER }.sumOf { it.lineTotalMinor }
        return lines.sumOf { it.depositMinor } + (others * shopDepositPercent + 99) / 100
    }
}

/** The only place totals are computed: unit prices and fees from the database, arithmetic in code (hard rule). */
object Pricing {
    fun quote(lines: List<OrderLine>, delivery: DeliveryQuote, shopDepositPercent: Int = 0): Quote {
        require(lines.isNotEmpty()) { "An order needs at least one item" }
        require(lines.all { it.qty > 0 }) { "Quantities must be positive" }
        require(delivery.feeMinor >= 0) { "Delivery fee can't be negative" }
        require(shopDepositPercent in 0..100) { "A deposit is 0 to 100 percent" }
        return Quote(lines, delivery, shopDepositPercent)
    }

    /**
     * Applies quantity prices: each line's unit price is its product's price for the product's total quantity in
     * the order, so 3 red + 3 blue reach a "6 or more" price together.
     */
    fun lines(raw: List<OrderLine>): List<OrderLine> {
        val perProduct = raw.groupBy { it.product.id }.mapValues { (_, ls) -> ls.sumOf { it.qty } }
        return raw.map { it.copy(unitPriceMinor = it.product.unitPrice(perProduct.getValue(it.product.id))) }
    }
}
