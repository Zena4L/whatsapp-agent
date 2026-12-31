package com.orderassistant.shop

import java.time.LocalDate

/** How a product is sold (Phase C.2). Only STOCK and ONE_OFF count stock; the others are made or bought per order. */
enum class SellingMode {
    /** Counted stock, reserved on confirmation. */
    STOCK,

    /** One piece of each option (thrift, handmade): once sold it's gone. */
    ONE_OFF,

    /** Made for each order: ready in [Selling.leadDays], at most [Selling.dailyCap] a day. */
    MADE_TO_ORDER,

    /** Ordered from a supplier: arrives later, with [Selling.depositPercent] paid first. */
    PRE_ORDER,

    /** A service booked into a free time slot (Phase C.3): [Selling.durationMinutes] long, done where [Selling.serviceAt] says. */
    SERVICE;

    val tracksStock: Boolean get() = this == STOCK || this == ONE_OFF
}

/** Where a service is done. HOME visits only go to the shop's own delivery areas, for their fee. */
enum class ServiceAt { SHOP, HOME, BOTH }

/** From [minQty] of this product in one order, each costs [priceMinor] (wholesale / bulk price). */
data class PriceBreak(val minQty: Int = 0, val priceMinor: Long = 0)

/** A custom detail the customer gave for an order line ("Message on the cake" = "Happy birthday Ama"), kept word for word. */
data class LineDetail(val name: String = "", val value: String = "")

/** A detail collected while the order is put together, for every line of [productCode]. */
data class ItemDetail(val productCode: String = "", val name: String = "", val value: String = "")

/** A product's selling terms, as the seller set them. */
data class Selling(
    val mode: SellingMode = SellingMode.STOCK,
    /** MADE_TO_ORDER: days until it's ready (0 = the same day). */
    val leadDays: Int? = null,
    /** MADE_TO_ORDER: the most that can be ordered in one day; null = no limit. */
    val dailyCap: Int? = null,
    /** PRE_ORDER: arrives in about this many days... */
    val arrivesInDays: Int? = null,
    /** ...or around this date (takes precedence). */
    val arrivesOn: LocalDate? = null,
    /** PRE_ORDER: percent of the item total paid before the order is placed with the supplier. */
    val depositPercent: Int = 0,
    /** What to ask for each line, in order ("Message on the cake", "Name on the jersey"). */
    val details: List<String> = emptyList(),
    /** Lower unit prices for larger quantities, any order. */
    val priceBreaks: List<PriceBreak> = emptyList(),
    /** SERVICE: how long one takes. */
    val durationMinutes: Int? = null,
    /** SERVICE: at the shop, at the customer's home, or either (the customer is asked). */
    val serviceAt: ServiceAt = ServiceAt.SHOP,
) {
    /** The unit price for [qty] of this product in one order: the best break reached, else [listPriceMinor]. */
    fun unitPrice(listPriceMinor: Long, qty: Int): Long =
        priceBreaks.filter { qty >= it.minQty }.maxByOrNull { it.minQty }?.priceMinor ?: listPriceMinor

    companion object {
        const val MAX_DETAILS = 3
        const val MAX_DETAIL_ANSWER = 200
        const val MAX_BREAKS = 5
    }
}
