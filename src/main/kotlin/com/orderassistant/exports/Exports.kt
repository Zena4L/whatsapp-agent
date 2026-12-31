package com.orderassistant.exports

import com.orderassistant.insights.DemandRow
import com.orderassistant.insights.Overview
import com.orderassistant.orders.OrdersView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Phase I.8: the three exports as CSV text. Pure code; times in the shop's time zone, money as plain numbers. */
object Exports {
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.UK)

    fun customers(rows: List<CustomerExport>, zone: ZoneId, currency: String): String = Csv.write(
        listOf("Name", "Phone", "First message", "Last message", "Messages", "Orders", "Spent ($currency)", "Tags", "Notes"),
        rows.map { r ->
            listOf(r.name ?: "", phone(r.phone ?: r.waUserId), at(r.firstSeen, zone), r.lastAt?.let { at(it, zone) }, r.messages, r.orders,
                Csv.money(r.spentMinor), r.tags.joinToString("; "), r.notes)
        },
    )

    fun orders(rows: List<OrderLineExport>, zone: ZoneId, currency: String): String = Csv.write(
        listOf("Order", "Placed", "Status", "Customer", "Phone", "Product", "Options", "Details", "Qty", "Unit price ($currency)",
            "Line total ($currency)", "Delivery fee ($currency)", "Order total ($currency)", "Paid ($currency)", "Region", "Delivery to", "By bus"),
        rows.map { r ->
            listOf(OrdersView.ref(r.orderId), at(r.createdAt, zone), Overview.statusLabel(r.status), r.customer, r.phone?.let(::phone),
                r.product, r.options, r.details, r.qty, Csv.money(r.unitPriceMinor), Csv.money(r.unitPriceMinor * r.qty),
                Csv.money(r.deliveryFeeMinor), Csv.money(r.totalMinor), Csv.money(r.paidMinor), r.region, r.location,
                if (r.byBus) "Yes" else "No")
        },
    )

    /** Lost demand: [stock], [product] and [areas] are the Insights page's three lists. */
    fun lostDemand(stock: List<DemandRow>, product: List<DemandRow>, areas: List<DemandRow>, productNames: Map<String, String>, zone: ZoneId): String =
        Csv.write(
            listOf("What happened", "Asked for", "People", "Last asked"),
            stock.map { listOf("Sold out", Overview.stockLabel(it.detail, productNames), it.people, at(it.lastAsked, zone)) } +
                product.map { listOf("Not on your list", it.detail, it.people, at(it.lastAsked, zone)) } +
                areas.map { listOf("Area not delivered to", it.detail, it.people, at(it.lastAsked, zone)) },
        )

    /** "233200029901" → "233 20 002 9901": spaces keep a spreadsheet from turning it into 2.33E+11. */
    fun phone(digits: String): String {
        val d = digits.filter(Char::isDigit)
        return if (d.length == 12 && d.startsWith("233")) "${d.take(3)} ${d.substring(3, 5)} ${d.substring(5, 8)} ${d.substring(8)}" else digits
    }

    private fun at(i: Instant, zone: ZoneId) = time.format(i.atZone(zone))

    /** "orders-ama-s-closet-30d-2026-12-31.csv" */
    fun filename(kind: String, shop: String, periodKey: String, today: java.time.LocalDate): String {
        val slug = shop.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "shop" }
        return "$kind-$slug-$periodKey-$today.csv"
    }
}
