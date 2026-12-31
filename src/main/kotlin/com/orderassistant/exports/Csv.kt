package com.orderassistant.exports

import java.math.BigDecimal

/**
 * Phase I.8: CSV the seller opens in Excel or Google Sheets. UTF-8 with a byte-order mark (so Excel reads Ghanaian
 * names and "₵" right), CRLF line ends, RFC 4180 quoting (the same rules [com.orderassistant.console.ProductCsv]
 * reads), and text that a spreadsheet would run as a formula made inert.
 */
object Csv {
    const val BOM = "\uFEFF"

    fun write(header: List<String>, rows: List<List<Any?>>): String = buildString {
        append(BOM)
        append(line(header))
        rows.forEach { append(line(it)) }
    }

    fun line(cells: List<Any?>): String = cells.joinToString(",", postfix = "\r\n") { cell(it) }

    fun cell(value: Any?): String {
        val text = when (value) {
            null -> ""
            is Number, is Boolean -> return value.toString()
            else -> value.toString()
        }
        // Customer-written text ("=HYPERLINK(...)", "+233...", "@SUM") must not become a formula: prefix a quote.
        val safe = if (text.isNotEmpty() && text[0] in FORMULA_START) "'$text" else text
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }

    /** Minor units → "450.00": a number a spreadsheet can add up. */
    fun money(minor: Long): BigDecimal = BigDecimal.valueOf(minor, 2)

    private val FORMULA_START = setOf('=', '+', '-', '@', '\t', '\r')
}
