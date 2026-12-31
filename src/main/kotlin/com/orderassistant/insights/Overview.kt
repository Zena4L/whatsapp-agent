package com.orderassistant.insights

import com.orderassistant.shop.Money
import com.orderassistant.sql.VOICE_MODALITIES
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** One headline tile: value, change from the previous period and a small trend line. */
data class KpiTile(val label: String, val value: String, val delta: String?, val tone: String, val note: String, val spark: String)

data class Option(val key: String, val label: String, val active: Boolean)
data class TableRow(val label: String, val count: Long, val share: Int)
data class ProductRow(val name: String, val askedBy: Long, val ordered: Long, val revenue: String)
data class AttentionItem(val label: String, val count: Long, val detail: String?, val href: String, val tone: String)

data class OverviewView(
    val period: Period,
    val periods: List<Option>,
    val tiles: List<KpiTile>,
    val daily: SvgCharts.BarLine,
    val dailyNote: String?,
    val funnel: List<SvgCharts.HBar>,
    val funnelNote: String?,
    val funnelFollowUp: Boolean,
    val intents: List<TableRow>,
    val voiceNote: String?,
    val heatmap: SvgCharts.Heatmap,
    val peakNote: String?,
    val products: List<ProductRow>,
    val regions: List<SvgCharts.HBar>,
    val regionNote: String?,
    val since: LocalDate?,
) {
    val empty: Boolean get() = tiles.firstOrNull()?.value == "0"
}

/** Phase I.3: turns the insight numbers into what the Overview page shows. Pure code, no database. */
object Overview {

    private val DAY = DateTimeFormatter.ofPattern("EEEE d MMM", Locale.UK)
    private val SHORT = DateTimeFormatter.ofPattern("EEE d", Locale.UK)

    val INTENT_LABELS = linkedMapOf(
        "PLACE_ORDER" to "Ordering",
        "ASK_QUESTION" to "Questions (price, stock, delivery)",
        "ORDER_STATUS" to "Where is my order?",
        "CHANGE_ORDER" to "Changing an order",
        "OTHER" to "Greetings, other",
    )
    val HOURS = listOf("12a", "2a", "4a", "6a", "8a", "10a", "12p", "2p", "4p", "6p", "8p", "10p")
    val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    fun periods(current: Period) = listOf(Period.TODAY to "Today", Period.DAYS_7 to "7 days", Period.DAYS_30 to "30 days")
        .map { (k, l) -> Option(k, l, current.key == k) }

    data class Inputs(
        val period: Period,
        val now: Kpis,
        val before: Kpis,
        val chartDays: List<DayCount>,
        val revenueByDay: List<Long>,
        val funnel: Funnel,
        val intents: Map<String, Long>,
        val modalities: Map<String, Long>,
        val busy: List<List<Long>>,
        val products: List<ProductStat>,
        val regions: List<RegionStat>,
        val firstTurnAt: Instant?,
        val currency: String,
    )

    fun build(i: Inputs): OverviewView {
        val money = { minor: Long -> Money.format(minor, i.currency) }
        val n = i.now
        val b = i.before
        val periodDays = i.chartDays.takeLast(i.period.days)
        val tiles = listOf(
            KpiTile("People who messaged", n.contacted.toString(), change(n.contacted, b.contacted), tone(n.contacted, b.contacted),
                "${n.newContacted} new, ${n.returning} returning", SvgCharts.spark(periodDays.map { it.people })),
            KpiTile("Orders confirmed", n.confirmedOrders.toString(), change(n.confirmedOrders, b.confirmedOrders), tone(n.confirmedOrders, b.confirmedOrders),
                cancelledNote(n), SvgCharts.spark(periodDays.map { it.orders })),
            KpiTile("Revenue", money(n.revenueMinor), change(n.revenueMinor, b.revenueMinor), tone(n.revenueMinor, b.revenueMinor),
                if (n.keptOrders > 0) "Average order ${money(n.averageOrderMinor)}" else "From confirmed orders", SvgCharts.spark(i.revenueByDay)),
            KpiTile("Conversion", "${n.conversionPercent.roundToInt()}%", points(n, b), tone(n.conversionPercent, b.conversionPercent),
                "${n.confirmedCustomers} of ${n.contacted} people ordered", ""),
            KpiTile("Bot reply time", n.replyMedianSeconds?.let(::seconds) ?: "–", null, "flat",
                n.replyP90Seconds?.let { "9 in 10 answered within ${seconds(it)}" } ?: "No replies in this period", ""),
            KpiTile("Asked for a person", n.handoffs.toString(), change(n.handoffs, b.handoffs), if (n.handoffs > b.handoffs) "bad" else "flat",
                if (n.repeatCustomers > 0) "${n.repeatCustomers} repeat ${plural(n.repeatCustomers, "customer")} ordered" else "Hand-offs to you", ""),
        )

        // A single day has no shape: show the week it ends, with that day picked out.
        val highlightFrom = if (i.period.days == 1) i.chartDays.size - 1 else 0
        val daily = SvgCharts.barLine(
            i.chartDays.map { if (i.chartDays.size > 14) it.day.dayOfMonth.toString() else SHORT.format(it.day) },
            i.chartDays.map { it.people }, i.chartDays.map { it.orders }, highlightFrom = highlightFrom,
        )
        val busiest = periodDays.filter { it.people > 0 }.maxByOrNull { it.people }
        val dailyNote = busiest?.takeIf { periodDays.size > 1 }?.let {
            "Busiest day: ${DAY.format(it.day)}, ${it.people} ${plural(it.people, "person", "people")}, ${it.orders} ${plural(it.orders, "order")} confirmed."
        }

        val f = i.funnel
        val stages = listOf("Messaged" to f.contacted, "Showed interest" to f.interested, "Started an order" to f.started,
            "Got a price" to f.priced, "Confirmed" to f.confirmed)
        val funnel = SvgCharts.hbars(stages, stages.map { (_, v) -> if (f.contacted == 0L) "0" else "$v · ${(v * 100.0 / f.contacted).roundToInt()}%" }, f.contacted)
        val drop = stages.zipWithNext().maxByOrNull { (a, c) -> a.second - c.second }?.takeIf { (a, c) -> a.second - c.second > 0 }
        val funnelNote = drop?.let { (a, c) ->
            val lost = a.second - c.second
            "The biggest drop is ${a.first.lowercase()} → ${c.first.lowercase()}: $lost ${plural(lost, "person", "people")}."
        }

        val intentTotal = i.intents.values.sum()
        val intents = INTENT_LABELS.mapNotNull { (k, label) ->
            i.intents[k]?.let { TableRow(label, it, if (intentTotal == 0L) 0 else (it * 100.0 / intentTotal).roundToInt()) }
        }.sortedByDescending { it.count }
        val messages = i.modalities.values.sum()
        val voice = VOICE_MODALITIES.sumOf { i.modalities[it] ?: 0 }
        val voiceNote = if (messages == 0L) null else "${(voice * 100.0 / messages).roundToInt()}% of messages were voice notes."

        val heatmap = SvgCharts.heatmap(WEEKDAYS, HOURS, i.busy)
        val peak = i.busy.flatMapIndexed { d, row -> row.mapIndexed { h, v -> Triple(d, h, v) } }.filter { it.third > 0 }.maxByOrNull { it.third }
        val peakNote = peak?.let { (d, h, _) ->
            val day = java.time.DayOfWeek.of(d + 1).getDisplayName(TextStyle.FULL, Locale.UK)
            "Peak: $day ${hourRange(h * 2)}." + (n.replyMedianSeconds?.let { " The bot answered in a median of ${seconds(it)}." } ?: "")
        }

        val products = i.products.map { ProductRow(it.name, it.askedBy, it.orderedQty, money(it.revenueMinor)) }
        val regionTotal = i.regions.sumOf { it.orders }
        val regions = SvgCharts.hbars(
            i.regions.take(6).map { it.region to it.orders },
            i.regions.take(6).map { "${it.orders} · ${if (it.byBus) "by bus" else "your areas"}" },
        )
        val byBus = i.regions.filter { it.byBus }.sumOf { it.orders }
        val regionNote = if (regionTotal == 0L) null else "$byBus of $regionTotal ${plural(regionTotal, "order")} went by bus."

        return OverviewView(
            i.period, periods(i.period), tiles, daily, dailyNote, funnel, funnelNote,
            drop?.second?.first == "Confirmed", intents, voiceNote, heatmap, peakNote, products, regions, regionNote,
            i.firstTurnAt?.atZone(i.period.zone)?.toLocalDate()?.takeIf { it.isAfter(i.period.from) },
        )
    }

    fun attention(
        a: Attention, currency: String, now: Instant, productNames: Map<String, String> = emptyMap(),
        staleAfter: java.time.Duration = java.time.Duration.ofHours(2),
    ): List<AttentionItem> = listOf(
        AttentionItem("Chats waiting for you", a.openHandoffs + a.pausedChats,
            a.latestHandoffCustomer?.let { "$it: ${a.latestHandoffReason} · ${ago(a.latestHandoffAt, now)}" },
            "/console/conversations?filter=needs", if (a.openHandoffs > 0) "urgent" else "calm"),
        AttentionItem("Confirmed, not sent yet", a.toSend, a.oldestToSendAt?.let { "Oldest confirmed ${ago(it, now)}" },
            "/console/orders?tab=confirmed", if (a.toSend > 0) "warn" else "calm"),
        AttentionItem("Prices waiting over ${waitLabel(staleAfter)}", a.stalePrices, if (a.stalePrices > 0) "${Money.format(a.stalePricesMinor, currency)} in carts" else null,
            "/console/insights#carts", if (a.stalePrices > 0) "warn" else "calm"),
        AttentionItem("Asked for sold-out items", a.soldOutAskers, a.topSoldOut?.let { stockLabel(it, productNames) }?.let { "Most asked: $it" },
            "/console/insights#stock", if (a.soldOutAskers > 0) "warn" else "calm"),
    )

    /** "2 h", "90 min", "1 day": the abandoned-cart threshold as the seller reads it. */
    fun waitLabel(d: java.time.Duration): String = when {
        d.toMinutes() < 60 || d.toMinutes() % 60 != 0L -> "${d.toMinutes()} min"
        d.toHours() % 24 == 0L -> "${d.toDays()} ${plural(d.toDays(), "day")}"
        else -> "${d.toHours()} h"
    }

    /** "SNK|black|42" → "Air sneakers black, size 42" (the code when the product is gone). Names keyed by lower-case code. */
    fun stockLabel(detail: String, productNames: Map<String, String> = emptyMap()): String {
        val parts = detail.split('|').map { it.trim() }.filter { it.isNotEmpty() && it != "null" }
            .mapIndexed { i, p -> if (i == 0) productNames[p.lowercase()] ?: p else p }
        return when (parts.size) {
            0 -> detail
            1 -> parts[0]
            2 -> "${parts[0]} ${parts[1]}"
            else -> "${parts[0]} ${parts[1]}, size ${parts[2]}"
        }
    }

    /** Order statuses in the seller's words. */
    fun statusLabel(status: String): String = when (status) {
        "PENDING_CONFIRMATION" -> "Waiting for the customer"
        "CONFIRMED" -> "Confirmed"
        "PAID" -> "Paid"
        "PART_PAID" -> "Part paid"
        "OUT_FOR_DELIVERY" -> "Out for delivery"
        "DELIVERED" -> "Delivered"
        "CANCELLED" -> "Cancelled"
        else -> status.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    fun seconds(s: Double): String = when {
        s < 60 -> "${s.roundToInt()} s"
        s < 3600 -> "${(s / 60).roundToInt()} min"
        else -> "${(s / 3600).roundToInt()} h"
    }

    fun ago(at: Instant?, now: Instant): String {
        if (at == null) return ""
        val d = Duration.between(at, now)
        return when {
            d.toMinutes() < 1 -> "just now"
            d.toMinutes() < 60 -> "${d.toMinutes()} min ago"
            d.toHours() < 24 -> "${d.toHours()} h ago"
            else -> "${d.toDays()} ${plural(d.toDays(), "day")} ago"
        }
    }

    fun change(now: Long, before: Long): String? = when {
        now == 0L && before == 0L -> null
        before == 0L -> "new"
        else -> {
            val pct = ((now - before) * 100.0 / before).roundToInt()
            if (pct == 0) "same" else (if (pct > 0) "+" else "−") + "${abs(pct)}%"
        }
    }

    private fun points(n: Kpis, b: Kpis): String? {
        if (n.contacted == 0L || b.contacted == 0L) return null
        val d = (n.conversionPercent - b.conversionPercent).roundToInt()
        return if (d == 0) "same" else (if (d > 0) "+" else "−") + "${abs(d)} pts"
    }

    private fun tone(now: Number, before: Number): String = when {
        now.toDouble() > before.toDouble() -> "good"
        now.toDouble() < before.toDouble() -> "bad"
        else -> "flat"
    }

    private fun cancelledNote(n: Kpis): String {
        val cancelled = n.confirmedOrders - n.keptOrders
        return if (cancelled > 0) "$cancelled cancelled later" else "${n.confirmedCustomers} ${plural(n.confirmedCustomers, "customer")}"
    }

    /** 18 → "6–8 pm", 10 → "10 am–12 pm", 22 → "10 pm–12 am". */
    fun hourRange(from: Int): String {
        fun h(x: Int) = if (x % 12 == 0) 12 else x % 12
        fun s(x: Int) = if (x < 12) "am" else "pm"
        val to = (from + 2) % 24
        return if (s(from) == s(to)) "${h(from)}–${h(to)} ${s(to)}" else "${h(from)} ${s(from)}–${h(to)} ${s(to)}"
    }

    fun plural(n: Long, one: String, many: String = one + "s") = if (n == 1L) one else many
}
