package com.orderassistant.orders

import com.orderassistant.insights.Overview
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class OrderListItem(
    val id: String, val ref: String, val customerId: String, val customer: String, val items: String, val total: String,
    val status: String, val statusLabel: String, val payment: String?, val paymentTone: String, val date: String,
    val region: String?, val byBus: Boolean, val waiting: String?,
)

data class TimelineItem(val label: String, val detail: String?, val when_: String, val tone: String)

/** Phase I.5: wording for the Orders pages. Pure code. */
object OrdersView {
    private val dateTime = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.UK)

    /** A short reference sellers can say on the phone: the start of the order id. */
    fun ref(id: java.util.UUID): String = "#" + id.toString().take(6).uppercase()

    /** "Paid", "Part paid" or "Unpaid" from the payments recorded (never from the order status). */
    fun payment(status: String, totalMinor: Long, paidMinor: Long): Pair<String?, String> = when {
        status == "PENDING_CONFIRMATION" || status == "CANCELLED" -> (if (paidMinor > 0) "Payment recorded" else null) to "plain"
        paidMinor >= totalMinor && totalMinor > 0 -> "Paid" to "brand"
        paidMinor > 0 -> "Part paid" to "warn"
        else -> "Unpaid" to "plain"
    }

    fun row(r: OrderRow, currency: String, zone: ZoneId, now: Instant = Instant.now()): OrderListItem {
        val (pay, tone) = payment(r.status, r.totalMinor, r.paidMinor)
        val waiting = if (r.status in OrderTab.CONFIRMED.statuses || r.status == "OUT_FOR_DELIVERY") age(r.changedAt, now) else null
        return OrderListItem(r.id.toString(), ref(r.id), r.customerId.toString(), r.customer, r.items,
            com.orderassistant.shop.Money.format(r.totalMinor, currency), r.status, Overview.statusLabel(r.status), pay, tone,
            dateTime.format(r.createdAt.atZone(zone)), r.region, r.byBus, waiting)
    }

    fun timeline(events: List<OrderEventRow>, zone: ZoneId): List<TimelineItem> = events.map { e ->
        val who = when (e.actor) {
            "SELLER" -> e.seller ?: "you"
            "CUSTOMER" -> "the customer"
            "AGENT" -> "the bot"
            else -> null
        }
        val label = when (e.to) {
            "PENDING_CONFIRMATION" -> "Price sent"
            "CONFIRMED" -> "Confirmed"
            "OUT_FOR_DELIVERY" -> "Out for delivery"
            "DELIVERED" -> "Delivered"
            "CANCELLED" -> if (e.reason == "superseded") "Replaced by a newer price" else "Cancelled"
            "PAID" -> "Paid"
            "PART_PAID" -> "Part paid"
            else -> Overview.statusLabel(e.to)
        }
        val detail = listOfNotNull(
            who?.let { "by $it" },
            e.reason?.takeIf { it != "superseded" && it != "backfill" },
            if (e.reason == "backfill") "from before order history was kept" else null,
        ).joinToString(" · ").ifEmpty { null }
        val tone = when (e.to) { "CANCELLED" -> "bad"; "DELIVERED", "CONFIRMED" -> "good"; else -> "plain" }
        TimelineItem(label, detail, dateTime.format(e.at.atZone(zone)), tone)
    }

    /** "120", "120.5", "1,200.00" → minor units; null when it isn't a positive amount. */
    fun parseAmount(text: String?): Long? = runCatching {
        val v = BigDecimal(text!!.trim().replace(",", "").removePrefix("GHS").trim())
        if (v.signum() <= 0 || v.scale() > 2) null else v.movePointRight(2).longValueExact()
    }.getOrNull()

    fun age(since: Instant, now: Instant): String {
        val d = Duration.between(since, now)
        return when {
            d.toHours() < 1 -> "${maxOf(d.toMinutes(), 1)} min"
            d.toHours() < 48 -> "${d.toHours()} h"
            else -> "${d.toDays()} days"
        }
    }

    val METHODS = listOf("MoMo", "Cash", "Bank transfer", "Other")
}
