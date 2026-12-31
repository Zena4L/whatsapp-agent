package com.orderassistant.inbox

import tools.jackson.databind.ObjectMapper
import com.orderassistant.sql.isVoice
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One bubble in the seller's view of a chat. [side]: customer, bot, seller or system. */
data class Bubble(
    val side: String, val text: String?, val transcript: String?, val voice: Boolean, val time: String,
    val chip: String?, val day: String?,
)

data class OrderCard(val id: String, val status: String, val label: String, val total: String, val date: String, val items: String)

data class InboxRow(
    val customerId: String, val name: String, val initials: String, val preview: String, val time: String,
    val tag: String?, val tagTone: String, val active: Boolean,
)

/** Phase I.4: turns stored messages into what the inbox and chat show. Pure code. */
class ChatView(private val zone: ZoneId, private val productNames: Map<String, String>, private val mapper: ObjectMapper) {

    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
    private val dayFmt = DateTimeFormatter.ofPattern("EEEE d MMM", Locale.UK)
    private val shortDay = DateTimeFormatter.ofPattern("d MMM", Locale.UK)

    fun bubbles(messages: List<ChatMessage>, today: LocalDate = LocalDate.now(zone)): List<Bubble> {
        var lastDay: LocalDate? = null
        return messages.map { m ->
            val day = m.at.atZone(zone).toLocalDate()
            val heading = if (day != lastDay) dayLabel(day, today) else null
            lastDay = day
            val side = when {
                m.direction == "IN" -> "customer"
                m.sentBy == "SELLER" -> "seller"
                m.sentBy == "SYSTEM" -> "system"
                else -> "bot"
            }
            val voice = isVoice(m.modality)
            Bubble(side, text(m, voice), if (voice) m.transcript else null, voice, clock.format(m.at.atZone(zone)),
                if (m.direction == "IN") chip(m) else null, heading)
        }
    }

    fun rows(chats: List<ChatSummary>, selected: java.util.UUID?, today: LocalDate = LocalDate.now(zone), now: Instant = Instant.now()): List<InboxRow> =
        chats.map { c ->
            val day = c.lastAt.atZone(zone).toLocalDate()
            val time = when {
                day == today -> clock.format(c.lastAt.atZone(zone))
                day == today.minusDays(1) -> "Yesterday"
                else -> shortDay.format(day)
            }
            val prefix = when { c.lastDirection != "OUT" -> ""; c.lastSentBy == "SELLER" -> "You: "; else -> "Bot: " }
            val preview = when (c.lastModality) {
                "VOICE_NOTE", "AUDIO" -> "Voice note"
                "LOCATION" -> "Location"
                "IMAGE" -> "Photo"
                else -> c.lastText?.replace('\n', ' ')?.take(80) ?: ""
            }
            val (tag, tone) = when {
                c.openHandoff != null -> "Asked for you" to "urgent"
                c.pausedUntil?.isAfter(now) == true -> "You're handling" to "warn"
                c.orders > 1 -> "Repeat" to "brand"
                c.orders == 1L -> "Customer" to "plain"
                else -> null to "plain"
            }
            InboxRow(c.customerId.toString(), c.name, initials(c.name), prefix + preview, time, tag, tone, c.customerId == selected)
        }

    /** What the bot understood from a customer message, in a few words. */
    fun chip(m: ChatMessage): String? {
        if (m.route == null) return null
        val what = when (m.intent) {
            "PLACE_ORDER" -> "order"
            "ASK_QUESTION" -> "question"
            "CHANGE_ORDER" -> "change"
            "ORDER_STATUS" -> "order status"
            "OTHER" -> if (m.route == "GREET") "greeting" else "other"
            else -> when (m.route) {
                "CONFIRM_ORDER" -> "tapped confirm"
                "CHANGE_ORDER" -> "tapped change"
                else -> null
            }
        }
        val products = products(m.products)
        val missing = when (m.missingKind) {
            "STOCK" -> "sold out"
            "FULL_TODAY" -> "fully booked today"
            "SLOT" -> "asked when"
            "FULFIL" -> "asked delivery or pickup"
            "BELOW_MINIMUM" -> "under the minimum order"
            "PLACE" -> "asked where (shop or home)"
            "DETAIL" -> "asked for the ${m.missingDetail?.substringAfter('|')?.lowercase() ?: "details"}"
            "PRODUCT" -> "not in your catalog" + (m.missingDetail?.let { ": $it" } ?: "")
            "NOT_SERVED" -> "no delivery to ${m.missingDetail ?: "that place"}"
            "LOCATION" -> "asked for the address"
            "OPTION" -> "asked which ${m.missingDetail?.substringAfter('|')?.lowercase() ?: "option"}"
            "COLOUR" -> "asked which colour"   // turns recorded before Phase C.1
            "SIZE" -> "asked which size"
            "UNCLEAR" -> "asked to explain"
            else -> null
        }
        val handoff = if (m.route == "HAND_OFF") "handed to you" + (m.missingDetail?.let { " ($it)" } ?: "") else null
        return listOfNotNull(what, products, if (handoff == null) missing else null, handoff).joinToString(" · ").ifEmpty { null }
    }

    private fun products(json: String?): String? {
        if (json.isNullOrBlank() || json == "[]") return null
        val items = runCatching { mapper.readTree(json) }.getOrNull() ?: return null
        return items.mapNotNull { item ->
            val code = item.get("code")?.asString()?.takeIf { it.isNotBlank() }
            val name = code?.let { productNames[it.lowercase()] ?: it } ?: item.get("mention")?.asString() ?: return@mapNotNull null
            val options = item.get("options")?.takeIf { it.isArray }?.mapNotNull { it.asString()?.takeIf(String::isNotBlank) }
                ?: listOfNotNull(item.get("colour")?.takeIf { !it.isNull }?.asString())   // turns recorded before Phase C.1
            val parts = listOf(name) + options + listOfNotNull(item.get("size")?.takeIf { !it.isNull }?.asString())
            val qty = item.get("qty")?.asInt() ?: 1
            parts.joinToString(" ") + if (qty > 1) " ×$qty" else ""
        }.joinToString(", ").ifEmpty { null }
    }

    private fun text(m: ChatMessage, voice: Boolean): String? = when {
        voice -> null
        m.modality == "LOCATION" -> m.text ?: "Shared a location"
        m.modality == "IMAGE" -> m.text?.let { "Photo: $it" } ?: "Sent a photo"
        else -> m.text
    }

    private fun dayLabel(day: LocalDate, today: LocalDate) = when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> dayFmt.format(day)
    }

    companion object {
        fun initials(name: String): String =
            name.split(' ', '-').filter { it.isNotBlank() && it[0].isLetter() }.take(2).joinToString("") { it.take(1).uppercase() }.ifEmpty { "#" }
    }
}
