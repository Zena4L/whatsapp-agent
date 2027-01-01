package com.orderassistant.insights

import com.orderassistant.shop.Money
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The summary as WhatsApp template parameters, and the same text filled in (what the Overview card shows). */
data class Summary(val params: List<String>, val text: String)

/**
 * Phase I.9: the seller's end-of-day summary, written in code from database numbers (never by the LLM).
 *
 * Business-initiated WhatsApp messages must use an approved template, so the wording lives in [TEMPLATE_BODY] and
 * only the eight values change. The human submits that exact body to Meta (docs/META_SETUP.md, section 5). Template
 * parameters may not hold new lines, so each value is one short line.
 */
object DailySummary {
    const val TEMPLATE_BODY =
        "{{1}} today ({{2}}): {{3}} messaged you and {{4}} confirmed, worth {{5}}. Still unpaid: {{6}}. To send out: {{7}}. {{8}}"

    private val day = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)

    data class Inputs(
        val shopName: String,
        val date: LocalDate,
        val today: Kpis,
        val attention: Attention,
        val unpaidOrders: Long,
        val unpaidMinor: Long,
        val currency: String,
        val productNames: Map<String, String> = emptyMap(),
        /** P9.5a: the plan warning (80% / 100% of AI replies, ending soon, stopped), or null. */
        val planNotice: String? = null,
    )

    fun compose(i: Inputs): Summary {
        val a = i.attention
        val waiting = listOfNotNull(
            (a.openHandoffs + a.pausedChats).takeIf { it > 0 }?.let { "${count(it, "chat")} waiting for you" },
            a.soldOutAskers.takeIf { it > 0 }?.let { n ->
                "${count(n, "person", "people")} asked for sold-out " + (a.topSoldOut?.let { Overview.stockLabel(it, i.productNames) } ?: "items")
            },
            a.stalePrices.takeIf { it > 0 }?.let { "${count(it, "price")} waiting for a yes" },
        )
        val params = listOf(
            i.shopName,
            day.format(i.date),
            count(i.today.contacted, "person", "people"),
            count(i.today.confirmedOrders, "order"),
            Money.format(i.today.revenueMinor, i.currency),
            if (i.unpaidOrders == 0L) "none" else "${count(i.unpaidOrders, "order")}, ${Money.format(i.unpaidMinor, i.currency)}",
            if (a.toSend == 0L) "none" else count(a.toSend, "order"),
            (if (waiting.isEmpty()) "Nothing else needs you." else "Needs you: " + waiting.joinToString("; ") + ".") +
                (i.planNotice?.trim()?.takeIf { it.isNotEmpty() }?.let { " $it" } ?: ""),
        ).map(::oneLine)
        return Summary(params, fill(params))
    }

    /**
     * The seller's phone as WhatsApp wants it (country code, digits only): "+233 24 123 4567" and "024 123 4567"
     * both give "233241234567". Null when it can't be a phone number.
     */
    fun waNumber(phone: String, countryCode: String = "233"): String? {
        val digits = phone.filter(Char::isDigit)
        val full = when {
            phone.trim().startsWith("+") || digits.startsWith("00") -> digits.removePrefix("00")
            digits.startsWith("0") -> countryCode + digits.drop(1)
            digits.startsWith(countryCode) -> digits
            else -> countryCode + digits
        }
        return full.takeIf { it.length in 10..15 }
    }

    /** [TEMPLATE_BODY] with its {{n}} filled in. */
    fun fill(params: List<String>): String =
        params.foldIndexed(TEMPLATE_BODY) { idx, text, value -> text.replace("{{${idx + 1}}}", value) }

    private fun count(n: Long, one: String, many: String = one + "s") = "$n ${if (n == 1L) one else many}"

    /** WhatsApp refuses template values with new lines, tabs or more than four spaces in a row. */
    private fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim().take(MAX_PARAM)

    private const val MAX_PARAM = 200
}
