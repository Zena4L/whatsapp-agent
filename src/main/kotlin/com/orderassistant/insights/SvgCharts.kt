package com.orderassistant.insights

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Phase I.2: chart geometry worked out in Kotlin, drawn as SVG by Thymeleaf (`console/charts.html`).
 * Everything is attributes (x, y, width, opacity), never inline styles: the console's CSP forbids them.
 */
object SvgCharts {

    data class Tick(val y: Int, val label: String)
    data class Bar(val x: Int, val y: Int, val width: Int, val height: Int, val label: String, val value: Long, val showLabel: Boolean, val highlight: Boolean)
    data class Dot(val x: Int, val y: Int, val value: Long)

    /** Bars (e.g. people who messaged) with a line on the same days (e.g. orders confirmed), each on its own scale. */
    data class BarLine(
        val width: Int, val height: Int, val bars: List<Bar>, val dots: List<Dot>, val linePoints: String,
        val ticks: List<Tick>, val baseline: Int, val plotLeft: Int, val plotRight: Int, val lineMax: Long,
    ) {
        val empty: Boolean get() = bars.all { it.value == 0L } && dots.all { it.value == 0L }
    }

    /** One row of a horizontal bar list (funnel, top regions, reasons): [percent] of the largest value. */
    data class HBar(val label: String, val value: Long, val percent: Int, val share: Int, val note: String? = null)

    data class Cell(val x: Int, val y: Int, val opacity: String, val value: Long, val title: String)
    data class Heatmap(val width: Int, val height: Int, val cells: List<Cell>, val rowLabels: List<Tick>, val colLabels: List<Pair<Int, String>>, val cellW: Int, val cellH: Int) {
        val empty: Boolean get() = cells.all { it.value == 0L }
    }

    /** Stacked share bar (intent mix, voice vs text). */
    data class Segment(val x: Double, val width: Double, val label: String, val value: Long, val share: Int, val colour: String)

    /** Round up to 1, 2, 2.5, 5 or 10 times a power of ten, so axis labels are easy to read. */
    fun niceMax(value: Long): Long {
        if (value <= 0) return 1
        if (value <= 5) return value
        val exp = 10.0.pow(floor(log10(value.toDouble())))
        val f = value / exp
        val nice = listOf(1.0, 2.0, 2.5, 5.0, 10.0).first { it >= f - 1e-9 }
        return ceil(nice * exp).toLong()
    }

    fun barLine(labels: List<String>, bars: List<Long>, line: List<Long>, width: Int = 720, height: Int = 240, highlightFrom: Int = 0): BarLine {
        require(labels.size == bars.size && bars.size == line.size) { "Series lengths differ" }
        val left = 40; val right = width - 8; val top = 16; val baseline = height - 30
        val plotH = baseline - top
        val n = max(bars.size, 1)
        val slot = (right - left).toDouble() / n
        val barW = max(2, (slot * 0.62).roundToInt())
        // One scale for both: orders can never outnumber the people who messaged, and two axes would mislead.
        val barMax = niceMax(maxOf(bars.maxOrNull() ?: 0, line.maxOrNull() ?: 0))
        val lineMax = barMax
        val every = max(1, ceil(n / 14.0).toInt())   // at most ~14 day labels
        val drawn = bars.mapIndexed { i, v ->
            val h = (v.toDouble() / barMax * plotH).roundToInt()
            val x = (left + i * slot + (slot - barW) / 2).roundToInt()
            Bar(x, baseline - h, barW, h, labels[i], v, i % every == 0 || i == n - 1, i >= highlightFrom)
        }
        val dots = line.mapIndexed { i, v ->
            Dot((left + i * slot + slot / 2).roundToInt(), (baseline - v.toDouble() / lineMax * plotH).roundToInt(), v)
        }
        val ticks = listOf(0L, barMax / 2, barMax).distinct().map { Tick((baseline - it.toDouble() / barMax * plotH).roundToInt(), it.toString()) }
        return BarLine(width, height, drawn, dots, dots.joinToString(" ") { "${it.x},${it.y}" }, ticks, baseline, left, right, lineMax)
    }

    fun hbars(rows: List<Pair<String, Long>>, notes: List<String?> = emptyList(), scaleTo: Long? = null): List<HBar> {
        val top = scaleTo ?: rows.maxOfOrNull { it.second } ?: 0
        val total = rows.sumOf { it.second }
        return rows.mapIndexed { i, (label, v) ->
            HBar(label, v, if (top <= 0) 0 else (v * 100.0 / top).roundToInt().coerceIn(0, 100),
                if (total <= 0) 0 else (v * 100.0 / total).roundToInt(), notes.getOrNull(i))
        }
    }

    /** [values] is rows × columns. */
    fun heatmap(rowNames: List<String>, colNames: List<String>, values: List<List<Long>>, cellW: Int = 26, cellH: Int = 20, gap: Int = 3): Heatmap {
        val left = 38; val top = 18
        val peak = values.flatten().maxOrNull() ?: 0
        val cells = values.flatMapIndexed { r, row ->
            row.mapIndexed { c, v ->
                val opacity = if (peak <= 0 || v == 0L) 0.06 else 0.15 + 0.8 * (v.toDouble() / peak)
                Cell(left + c * (cellW + gap), top + r * (cellH + gap), "%.2f".format(java.util.Locale.ROOT, opacity), v,
                    "${rowNames[r]} ${colNames[c]}: $v")
            }
        }
        val rowLabels = rowNames.mapIndexed { r, name -> Tick(top + r * (cellH + gap) + cellH - 6, name) }
        val colLabels = colNames.mapIndexed { c, name -> (left + c * (cellW + gap) + cellW / 2) to name }
        val w = left + colNames.size * (cellW + gap)
        val h = top + rowNames.size * (cellH + gap)
        return Heatmap(w, h, cells, rowLabels, colLabels, cellW, cellH)
    }

    /** Polyline points for a small trend line in a [width] × [height] box; empty for fewer than two values. */
    fun spark(values: List<Long>, width: Int = 96, height: Int = 28): String {
        if (values.size < 2) return ""
        val peak = max(values.maxOrNull() ?: 0, 1)
        val step = (width - 2).toDouble() / (values.size - 1)
        return values.mapIndexed { i, v ->
            "${(1 + i * step).roundToInt()},${(height - 2 - v.toDouble() / peak * (height - 4)).roundToInt()}"
        }.joinToString(" ")
    }

    fun segments(rows: List<Pair<String, Long>>, colours: List<String>): List<Segment> {
        val total = rows.sumOf { it.second }
        if (total <= 0) return emptyList()
        var x = 0.0
        return rows.mapIndexed { i, row -> row to colours[i % colours.size] }.filter { it.first.second > 0 }.map { (row, colour) ->
            val w = row.second * 100.0 / total
            Segment(x, w, row.first, row.second, w.roundToInt(), colour).also { x += w }
        }
    }
}
