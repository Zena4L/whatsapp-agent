package com.orderassistant.console

import java.math.BigDecimal

/** One CSV row, ready to save. Price is in minor units. */
data class CsvProduct(
    val name: String,
    val priceMinor: Long,
    /** Options as named in the sheet, not yet checked (see [ProductOptions.clean]). */
    val options: List<Pair<String, List<String>>>,
    /** Null when the sheet gives no stock: existing options keep theirs, new ones start at 0. */
    val stock: Int?,
    val aliases: List<String>,
)

data class CsvResult(val products: List<CsvProduct>, val errors: List<String>)

/**
 * Product import (Phase S, S.3). Header row required; columns in any order:
 * name, price (in the shop's currency, e.g. 250 or 90.50), and optional colours, sizes, stock, aliases, and any
 * other option as a column named "option: <name>" (e.g. "option: Length" with "12 inch;14 inch").
 * Lists inside a cell are separated by ";" or "|" (commas would split the cell).
 */
object ProductCsv {
    const val TEMPLATE = "name,price,colours,sizes,stock,aliases\nAir Max sneakers,450,Black;White,40;41;42;43,5,airmax;nike\nTote bag,120,,,10,\n"
    private const val MAX_ROWS = 500

    fun parse(text: String): CsvResult {
        val rows = records(text.removePrefix("\uFEFF")).filter { r -> r.any { it.isNotBlank() } }
        if (rows.isEmpty()) return CsvResult(emptyList(), listOf("The file is empty."))
        val header = rows.first().map { it.trim().lowercase() }
        fun col(vararg names: String) = header.indexOfFirst { it in names }
        val nameCol = col("name", "product")
        val priceCol = col("price")
        if (nameCol < 0 || priceCol < 0) return CsvResult(emptyList(), listOf("The first row must name the columns, with at least \"name\" and \"price\"."))
        val coloursCol = col("colours", "colors", "colour", "color", "variants")
        val sizesCol = col("sizes", "size")
        val stockCol = col("stock", "quantity", "qty")
        val optionCols = header.withIndex().filter { it.value.startsWith("option:") }
            .map { (i, h) -> i to rows.first()[i].trim().substringAfter(':').trim() }
        val aliasesCol = col("aliases", "also called", "other names")

        val products = mutableListOf<CsvProduct>()
        val errors = mutableListOf<String>()
        for ((i, row) in rows.drop(1).withIndex()) {
            val line = i + 2
            if (i >= MAX_ROWS) { errors += "Only the first $MAX_ROWS products were read."; break }
            fun cell(c: Int) = if (c >= 0 && c < row.size) row[c].trim() else ""
            val name = cell(nameCol)
            if (name.isEmpty()) { errors += "Row $line: no name."; continue }
            val price = parsePrice(cell(priceCol))
            if (price == null) { errors += "Row $line ($name): price \"${cell(priceCol)}\" is not a number."; continue }
            val stockText = cell(stockCol)
            val stock = if (stockText.isEmpty()) null else stockText.toIntOrNull()?.takeIf { it >= 0 }
            if (stockText.isNotEmpty() && stock == null) { errors += "Row $line ($name): stock \"$stockText\" is not a whole number."; continue }
            val options = (listOf("Colour" to list(cell(coloursCol)), "Size" to list(cell(sizesCol))) +
                optionCols.map { (c, n) -> n to list(cell(c)) }).filter { it.second.isNotEmpty() }
            products += CsvProduct(name, price, options, stock, list(cell(aliasesCol)))
        }
        return CsvResult(products, errors)
    }

    /**
     * "450", "GHS 90.50", "₵1,200" -> minor units. Null for anything else: stripping every non-digit used to read
     * "2 for 100" as 2100 and "450 (was 500)" as 450500, and a very long number crashed the page.
     */
    fun parsePrice(text: String): Long? {
        val m = PRICE.matchEntire(text.trim()) ?: return null
        val major = m.groupValues[1].replace(",", "").toBigDecimalOrNull() ?: return null
        if (major > MAX_PRICE) return null
        val minor = m.groupValues[2].padEnd(2, '0').ifEmpty { "00" }
        return major.toLong() * 100 + minor.toLong()
    }

    private val PRICE = Regex("""(?i)(?:GHS|GH₵|GHC|₵|[A-Z]{3})?\s*(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?""")
    private val MAX_PRICE = BigDecimal(100_000_000)

    private fun list(cell: String) = cell.split(';', '|').map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

    /** RFC 4180-ish: quoted fields may hold commas, quotes ("") and new lines. */
    private fun records(text: String): List<List<String>> {
        val out = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { field.append('"'); i++ }
                ch == '"' && (quoted || field.isEmpty()) -> quoted = !quoted
                !quoted && ch == ',' -> { row += field.toString(); field.clear() }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row += field.toString(); field.clear(); out += row; row = mutableListOf()
                }
                else -> field.append(ch)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row += field.toString(); out += row }
        return out
    }
}
