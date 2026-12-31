package com.orderassistant.exports

import com.orderassistant.shop.LineDetail
import com.orderassistant.insights.DemandRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class ExportsTest {
    private val zone = ZoneId.of("Africa/Accra")
    private val at = Instant.parse("2026-12-30T18:05:00Z")

    @Test
    fun `cells are quoted like RFC 4180 and formulas are made inert`() {
        assertEquals("plain", Csv.cell("plain"))
        assertEquals("\"Adum, Kumasi\"", Csv.cell("Adum, Kumasi"))
        assertEquals("\"She said \"\"hi\"\"\"", Csv.cell("She said \"hi\""))
        assertEquals("\"two\nlines\"", Csv.cell("two\nlines"))
        assertEquals("'=HYPERLINK(\"x\")".let { "\"" + it.replace("\"", "\"\"") + "\"" }, Csv.cell("=HYPERLINK(\"x\")"))
        assertEquals("'+233 20", Csv.cell("+233 20"))
        assertEquals("'@SUM(A1)", Csv.cell("@SUM(A1)"))
        assertEquals("'-1", Csv.cell("-1"), "text that looks like a formula, even a number in text")
        assertEquals("450.00", Csv.cell(Csv.money(45000)))
        assertEquals("", Csv.cell(null))
    }

    @Test
    fun `files start with a byte-order mark and use CRLF`() {
        val text = Csv.write(listOf("a", "b"), listOf(listOf(1, "x")))
        assertEquals("\uFEFFa,b\r\n1,x\r\n", text)
    }

    @Test
    fun `orders export one row per line with money as numbers`() {
        val id = UUID.fromString("abcdef12-0000-0000-0000-000000000000")
        val line = OrderLineExport(id, at, "CONFIRMED", "Akosua", "233200029901", "Air sneakers", "Colour: black; Size: 42", 2, 45000, 2500, 92500, 20000,
            "Ashanti", "Adum, Kumasi", true)
        val cake = line.copy(product = "Birthday cake", options = null, qty = 1, unitPriceMinor = 25000,
            details = ExportsRepository.detailsText(listOf(LineDetail("Message on the cake", "Happy birthday, Ama!"))))
        val rows = Exports.orders(listOf(line, cake), zone, "GHS")
            .removePrefix(Csv.BOM).trimEnd().split("\r\n")
        assertEquals(3, rows.size)
        assertTrue(rows[0].startsWith("Order,Placed,Status,Customer,Phone,Product,Options,Details,Qty"))
        assertEquals("#ABCDEF,2026-12-30 18:05,Confirmed,Akosua,233 20 002 9901,Air sneakers,Colour: black; Size: 42,,2,450.00,900.00,25.00,925.00,200.00,Ashanti,\"Adum, Kumasi\",Yes", rows[1])
        assertTrue(rows[2].contains(",Birthday cake,,\"Message on the cake: Happy birthday, Ama!\",1,250.00,"), rows[2])
    }

    @Test
    fun `customers and lost demand read like the pages`() {
        val c = CustomerExport("Esi", null, "233200011111", at, null, 3, 0, 0, listOf("VIP", "wholesale"), 1)
        val customers = Exports.customers(listOf(c), zone, "GHS").removePrefix(Csv.BOM).split("\r\n")
        assertEquals("Esi,233 20 001 1111,2026-12-30 18:05,,3,0,0.00,VIP; wholesale,1", customers[1])

        val lost = Exports.lostDemand(listOf(DemandRow("SNK|black|42", 3, at)), listOf(DemandRow("Jordan 4", 1, at)), listOf(DemandRow("Tamale", 2, at)),
            mapOf("snk" to "Air sneakers"), zone).removePrefix(Csv.BOM).trimEnd().split("\r\n")
        assertEquals(listOf("What happened,Asked for,People,Last asked", "Sold out,\"Air sneakers (black, 42)\",3,2026-12-30 18:05",
            "Not on your list,Jordan 4,1,2026-12-30 18:05", "Area not delivered to,Tamale,2,2026-12-30 18:05"), lost)
    }

    @Test
    fun `file names are safe and say what and when`() {
        assertEquals("orders-ama-s-closet-osu-30d-2026-12-31.csv", Exports.filename("orders", "Ama's Closet (Osu)", "30d", LocalDate.of(2026, 12, 31)))
        assertEquals("customers-shop-all-2026-12-31.csv", Exports.filename("customers", "!!!", "all", LocalDate.of(2026, 12, 31)))
    }
}
