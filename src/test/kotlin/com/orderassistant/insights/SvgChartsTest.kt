package com.orderassistant.insights

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SvgChartsTest {

    @Test
    fun `axis maximum is rounded up to a nice number`() {
        assertEquals(1, SvgCharts.niceMax(0))
        assertEquals(1, SvgCharts.niceMax(1))
        assertEquals(10, SvgCharts.niceMax(7))
        assertEquals(25, SvgCharts.niceMax(23))
        assertEquals(50, SvgCharts.niceMax(41))
        assertEquals(100, SvgCharts.niceMax(100))
        assertEquals(2000, SvgCharts.niceMax(1999))
    }

    @Test
    fun `bars stand on the baseline and the tallest stays inside the plot`() {
        val c = SvgCharts.barLine(listOf("Mon", "Tue", "Wed"), listOf(0, 5, 10), listOf(1, 2, 0))
        assertFalse(c.empty)
        assertEquals(3, c.bars.size)
        c.bars.forEach { assertEquals(c.baseline, it.y + it.height) }
        assertEquals(0, c.bars[0].height)
        assertTrue(c.bars[2].y >= 16, "top padding kept")
        assertTrue(c.bars.zipWithNext().all { (a, b) -> a.x < b.x })
        assertTrue(c.bars.last().x + c.bars.last().width <= c.plotRight)
        assertEquals(listOf("0", "5", "10"), c.ticks.map { it.label })
        assertEquals(3, c.linePoints.split(" ").size)
        assertEquals(c.baseline, c.dots[2].y)
        val same = SvgCharts.barLine(listOf("a", "b"), listOf(0, 5), listOf(0, 5))
        assertEquals(same.bars[1].y, same.dots[1].y, "bars and line share one scale")
    }

    @Test
    fun `an empty series draws nothing and says so`() {
        val c = SvgCharts.barLine(listOf("a", "b"), listOf(0, 0), listOf(0, 0))
        assertTrue(c.empty)
        c.bars.forEach { assertEquals(0, it.height) }
        assertTrue(SvgCharts.heatmap(listOf("Mon"), listOf("0", "2"), listOf(listOf(0, 0))).empty)
        assertEquals(emptyList<SvgCharts.Segment>(), SvgCharts.segments(listOf("Text" to 0L), listOf("#000")))
    }

    @Test
    fun `30 day labels are thinned but the last one is always shown`() {
        val c = SvgCharts.barLine((1..30).map { "$it" }, List(30) { 1L }, List(30) { 0L })
        val shown = c.bars.filter { it.showLabel }
        assertTrue(shown.size in 10..16, shown.size.toString())
        assertTrue(c.bars.last().showLabel)
    }

    @Test
    fun `horizontal bars are scaled to the biggest and give shares of the total`() {
        val rows = SvgCharts.hbars(listOf("Order" to 30L, "Ask" to 10L, "Other" to 0L), listOf("note", null, null))
        assertEquals(listOf(100, 33, 0), rows.map { it.percent })
        assertEquals(listOf(75, 25, 0), rows.map { it.share })
        assertEquals("note", rows[0].note)
        assertEquals(listOf(50, 17), SvgCharts.hbars(listOf("a" to 3L, "b" to 1L), scaleTo = 6).map { it.percent })
    }

    @Test
    fun `heatmap shades by share of the busiest cell, as attributes`() {
        val h = SvgCharts.heatmap(listOf("Mon", "Tue"), listOf("0", "2", "4"), listOf(listOf(0, 2, 4), listOf(1, 0, 0)))
        assertEquals(6, h.cells.size)
        assertEquals("0.06", h.cells[0].opacity)
        assertEquals("0.95", h.cells[2].opacity)
        assertEquals("0.55", h.cells[1].opacity)
        assertEquals("Mon 4: 4", h.cells[2].title)
        assertTrue(h.cells.all { it.x + h.cellW <= h.width && it.y + h.cellH <= h.height })
    }

    @Test
    fun `a sparkline runs edge to edge, highest value at the top`() {
        assertEquals("1,26 48,2 95,14", SvgCharts.spark(listOf(0, 10, 5)))
        assertEquals("", SvgCharts.spark(listOf(3)))
        assertEquals("1,26 95,26", SvgCharts.spark(listOf(0, 0)))
    }

    @Test
    fun `segments fill 100 percent, skip zeros and keep each row's colour`() {
        val s = SvgCharts.segments(listOf("Text" to 3L, "Voice" to 0L, "Buttons" to 1L), listOf("#a", "#b", "#c"))
        assertEquals(listOf("Text", "Buttons"), s.map { it.label })
        assertEquals(listOf("#a", "#c"), s.map { it.colour })
        assertEquals(100.0, s.sumOf { it.width }, 1e-9)
        assertEquals(75.0, s[1].x, 1e-9)
    }
}
