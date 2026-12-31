package com.orderassistant.insights

import com.orderassistant.inbox.CustomerServiceWindow
import com.orderassistant.orders.OrdersView
import com.orderassistant.shop.Money
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One thing customers asked for that the shop couldn't sell. [missed] is an estimate in money, when we know a price. */
data class DemandItem(val label: String, val people: Long, val lastAsked: String, val missed: String?)

data class CartItem(
    val orderId: String, val ref: String, val customerId: String, val customer: String, val items: String, val total: String,
    val waiting: String, val canFollowUp: Boolean, val followedUp: String?, val windowLeft: String?,
)

data class InsightsView(
    val period: Period,
    val periods: List<Option>,
    val since: LocalDate?,
    val stock: List<DemandItem>,
    val stockMissed: String?,
    val notSold: List<DemandItem>,
    val areas: List<DemandItem>,
    val handoffs: List<SvgCharts.HBar>,
    val handoffTotal: Long,
    val carts: List<CartItem>,
    val cartsValue: String,
) {
    val empty: Boolean get() = stock.isEmpty() && notSold.isEmpty() && areas.isEmpty() && handoffs.isEmpty() && carts.isEmpty()
}

/** Phase I.7: lost sales and demand, in the seller's words. Pure code. */
object InsightsPage {
    private val dateTime = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.UK)

    data class Inputs(
        val period: Period,
        val stock: List<DemandRow>,
        val notSold: List<DemandRow>,
        val areas: List<DemandRow>,
        val handoffs: List<CountRow>,
        val carts: List<StaleCart>,
        val prices: Map<String, Pair<String, Long>>,
        val firstTurnAt: Instant?,
        val currency: String,
        val now: Instant = Instant.now(),
    )

    fun build(i: Inputs): InsightsView {
        val zone = i.period.zone
        val names = i.prices.mapValues { it.value.first }
        fun last(at: Instant) = Overview.ago(at, i.now)

        // Sold-out demand: one missed sale per person asking, at the product's price (an estimate, said so on the page).
        var missedTotal = 0L
        val stock = i.stock.map { d ->
            val price = i.prices[d.detail.substringBefore('|').trim().lowercase()]?.second
            price?.let { missedTotal += it * d.people }
            DemandItem(Overview.stockLabel(d.detail, names), d.people, last(d.lastAsked), price?.let { Money.format(it * d.people, i.currency) })
        }
        val notSold = i.notSold.map { DemandItem(it.detail.replaceFirstChar(Char::uppercase), it.people, last(it.lastAsked), null) }
        val areas = i.areas.map { DemandItem(it.detail.split(' ').joinToString(" ") { w -> w.replaceFirstChar(Char::uppercase) }, it.people, last(it.lastAsked), null) }

        val carts = i.carts.map { c ->
            val open = CustomerServiceWindow.isOpen(c.lastInboundAt, i.now)
            CartItem(c.orderId.toString(), OrdersView.ref(c.orderId), c.customerId.toString(), c.customer, c.items,
                Money.format(c.totalMinor, i.currency), OrdersView.age(c.createdAt, i.now), open,
                c.followedUpAt?.let { dateTime.format(it.atZone(zone)) }, CustomerServiceWindow.timeLeft(c.lastInboundAt, i.now))
        }

        return InsightsView(
            period = i.period,
            periods = Overview.periods(i.period),
            since = i.firstTurnAt?.atZone(zone)?.toLocalDate()?.takeIf { it.isAfter(i.period.from) },
            stock = stock,
            stockMissed = if (missedTotal > 0) Money.format(missedTotal, i.currency) else null,
            notSold = notSold,
            areas = areas,
            handoffs = SvgCharts.hbars(i.handoffs.map { it.label.replaceFirstChar(Char::uppercase) to it.count }),
            handoffTotal = i.handoffs.sumOf { it.count },
            carts = carts,
            cartsValue = Money.format(i.carts.sumOf { it.totalMinor }, i.currency),
        )
    }
}
