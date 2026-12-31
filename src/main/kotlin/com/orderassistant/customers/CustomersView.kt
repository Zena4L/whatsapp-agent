package com.orderassistant.customers

import com.orderassistant.inbox.ChatMessage
import com.orderassistant.sql.isVoice
import com.orderassistant.inbox.ChatView
import com.orderassistant.insights.Overview
import com.orderassistant.orders.OrdersView
import com.orderassistant.shop.Money
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class CustomerListItem(
    val id: String, val name: String, val initials: String, val phone: String?, val firstSeen: String, val lastContact: String,
    val messages: Long, val orders: Long, val spent: String, val tags: List<String>, val badge: String?, val badgeTone: String,
)

/** One line in a customer's history. [kind]: in, out, order or handoff. [day] is set on the first line of each day. */
data class HistoryItem(
    val kind: String, val title: String, val text: String?, val time: String, val day: String?, val link: String?, val tone: String,
)

data class NoteItem(val id: String, val text: String, val byline: String)

/** Phase I.6: wording for the Customers pages. Pure code. */
object CustomersView {
    private val shortDay = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
    private val dayFmt = DateTimeFormatter.ofPattern("EEEE d MMM yyyy", Locale.UK)
    private val dateTime = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.UK)

    const val MAX_TAGS = 10
    const val MAX_TAG_LENGTH = 24

    /** A status badge: what the seller most needs to know about this customer. */
    fun badge(openHandoff: Boolean, pausedUntil: Instant?, orders: Long, firstSeen: Instant, now: Instant): Pair<String?, String> = when {
        openHandoff -> "Asked for you" to "urgent"
        pausedUntil?.isAfter(now) == true -> "You're handling" to "warn"
        orders >= 2 -> "Repeat buyer" to "brand"
        orders == 1L -> "Bought once" to "plain"
        Duration.between(firstSeen, now) < Duration.ofDays(7) -> "New" to "plain"
        else -> null to "plain"
    }

    fun row(r: CustomerRow, currency: String, zone: ZoneId, now: Instant = Instant.now()): CustomerListItem {
        val (badge, tone) = badge(r.openHandoff, r.pausedUntil, r.orders, r.firstSeen, now)
        return CustomerListItem(r.id.toString(), r.name, ChatView.initials(r.name), r.phone, shortDay.format(r.firstSeen.atZone(zone)),
            r.lastAt?.let { Overview.ago(it, now) } ?: "never", r.messages, r.orders, Money.format(r.spentMinor, currency), r.tags, badge, tone)
    }

    /**
     * "VIP, pays late , vip" → [VIP, pays late]: trimmed, inner spaces squeezed, duplicates dropped ignoring case
     * (the first spelling wins), each cut to [MAX_TAG_LENGTH], at most [MAX_TAGS].
     */
    fun parseTags(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val seen = mutableSetOf<String>()
        return text.split(',', ';', '\n')
            .map { it.trim().replace(Regex("\\s+"), " ").take(MAX_TAG_LENGTH).trim() }
            .filter { it.isNotEmpty() && seen.add(it.lowercase()) }
            .take(MAX_TAGS)
    }

    fun notes(notes: List<CustomerNote>, zone: ZoneId): List<NoteItem> = notes.map {
        NoteItem(it.id.toString(), it.text, listOfNotNull(it.seller, dateTime.format(it.at.atZone(zone))).joinToString(" · "))
    }

    fun date(at: Instant?, zone: ZoneId): String = at?.let { shortDay.format(it.atZone(zone)) } ?: "—"

    /** Messages, order changes and hand-offs in one list, newest first. */
    fun history(
        messages: List<ChatMessage>,
        events: List<CustomerOrderEvent>,
        handoffs: List<CustomerHandoff>,
        zone: ZoneId,
        chip: (ChatMessage) -> String? = { null },
        today: LocalDate = LocalDate.now(zone),
    ): List<HistoryItem> {
        data class Raw(val at: Instant, val order: Int, val item: (time: String, day: String?) -> HistoryItem)

        val raws = mutableListOf<Raw>()
        messages.forEach { m ->
            val voice = isVoice(m.modality)
            val title = when {
                m.direction == "IN" && voice -> "Sent a voice note"
                m.direction == "IN" && m.modality == "LOCATION" -> "Shared a location"
                m.direction == "IN" && m.modality == "IMAGE" -> "Sent a photo"
                m.direction == "IN" -> "Wrote"
                m.sentBy == "SELLER" -> "You replied"
                m.sentBy == "SYSTEM" -> "Order update sent"
                else -> "Bot replied"
            }
            val body = (if (voice) m.transcript?.let { "“$it”" } else m.text)?.replace('\n', ' ')?.let { clip(it, 160) }
            val understood = if (m.direction == "IN") chip(m) else null
            val text = listOfNotNull(body, understood?.let { "Understood: $it" }).joinToString(" — ").ifEmpty { null }
            raws += Raw(m.at, if (m.direction == "IN") 0 else 1) { t, d ->
                HistoryItem(if (m.direction == "IN") "in" else "out", title, text, t, d, null, "plain")
            }
        }
        events.forEach { e ->
            val line = OrdersView.timeline(listOf(e.event), zone).first()
            raws += Raw(e.event.at, 2) { t, d ->
                HistoryItem("order", "Order ${OrdersView.ref(e.orderId)} · ${line.label}", line.detail, t, d, "/console/orders/${e.orderId}", line.tone)
            }
        }
        handoffs.forEach { h ->
            raws += Raw(h.at, 3) { t, d -> HistoryItem("handoff", "Handed to you", h.reason, t, d, null, if (h.resolvedAt == null) "bad" else "plain") }
            h.resolvedAt?.let { r -> raws += Raw(r, 3) { t, d -> HistoryItem("handoff", "Hand-off resolved", null, t, d, null, "good") } }
        }

        var lastDay: LocalDate? = null
        return raws.sortedWith(compareByDescending<Raw> { it.at }.thenByDescending { it.order }).map { r ->
            val zoned = r.at.atZone(zone)
            val day = zoned.toLocalDate()
            val heading = if (day != lastDay) dayLabel(day, today) else null
            lastDay = day
            r.item(clock.format(zoned), heading)
        }
    }

    private fun dayLabel(day: LocalDate, today: LocalDate) = when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> dayFmt.format(day)
    }

    private fun clip(s: String, max: Int) = if (s.length <= max) s else s.take(max - 1).trimEnd() + "…"
}
