package com.orderassistant.console

import java.math.BigDecimal

/** One CSV row, ready to save. Price is in minor units. */
data class CsvProduct(
    val name: String,
    val priceMinor: Long,
    val colours: List<String>,
    val sizes: List<String>,
    val stock: Int,
    val aliases: List<String>,
)

data class CsvResult(val products: List<CsvProduct>, val errors: List<String>)

/**
 * Product import (Phase S, S.3). Header row required; columns in any order:
 * name, price (in the shop's currency, e.g. 250 or 90.50), and optional colours, sizes, stock, aliases.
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
            val stock = if (stockText.isEmpty()) 0 else stockText.toIntOrNull()?.takeIf { it >= 0 }
            if (stock == null) { errors += "Row $line ($name): stock \"$stockText\" is not a whole number."; continue }
            products += CsvProduct(name, price, list(cell(coloursCol)), list(cell(sizesCol)), stock, list(cell(aliasesCol)))
        }
        return CsvResult(products, errors)
    }

    /** "450", "GHS 90.50", "1,200" -> minor units. Null if not a non-negative amount. */
    fun parsePrice(text: String): Long? {
        val cleaned = text.replace(Regex("[^0-9.]"), "")
        if (cleaned.isEmpty() || cleaned.count { it == '.' } > 1) return null
        val major = cleaned.toBigDecimalOrNull() ?: return null
        if (major.scale() > 2) return null
        return major.multiply(BigDecimal(100)).longValueExact()
    }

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
