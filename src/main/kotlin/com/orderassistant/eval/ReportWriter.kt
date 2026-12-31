package com.orderassistant.eval

import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path

object ReportWriter {
    private val mapper = jacksonObjectMapper()

    fun writeCsv(path: Path, rows: List<EvalRow>) {
        val header = listOf(
            "config", "sample", "modality", "intent_ok", "order_ok", "confidence", "convert_ms", "listen_ms",
            "extract_ms", "total_ms", "transcript", "expected", "extracted", "error",
        )
        val lines = rows.map { r ->
            listOf(
                r.config, r.sample.meta.id, r.sample.meta.modality.name, r.score.intentCorrect, r.score.orderCorrect,
                r.confidence?.let { "%.3f".format(it) }, r.convertMs, r.listenMs, r.extractMs, r.totalMs,
                r.transcript, mapper.writeValueAsString(r.sample.meta.expected), r.intent?.let { mapper.writeValueAsString(it) }, r.error,
            ).joinToString(",") { csv(it?.toString()) }
        }
        Files.write(path, listOf(header.joinToString(",")) + lines)
    }

    private fun csv(s: String?): String = if (s == null) "" else "\"" + s.replace("\"", "\"\"").replace("\n", " ") + "\""

    fun writeSummary(
        path: Path, rows: List<EvalRow>, props: EvalProperties, selected: List<String>,
        skipped: Map<String, String>, samples: List<EvalSample>,
    ) {
        val sb = StringBuilder()
        val voiceN = samples.count { it.meta.modality == Modality.VOICE_NOTE }
        sb.appendLine("# Eval results")
        sb.appendLine()
        sb.appendLine("Data: `${props.data}` (${samples.size} samples: $voiceN voice, ${samples.size - voiceN} text" +
            (if (samples.all { it.meta.synthetic }) ", **all synthetic**" else "") + "). Catalog: `${props.catalog}`.")
        sb.appendLine()
        for (key in selected) {
            val config = props.configs[key]!!
            sb.appendLine("## Config `$key`: ${config.description}")
            sb.appendLine()
            sb.appendLine("Listener `${config.listenerModel}` (${config.listenerMode}, hint=${config.listenerHint}); extractor `${config.extractorModel}`.")
            sb.appendLine()
            val skipReason = skipped[key]
            if (skipReason != null) {
                sb.appendLine("**Skipped:** $skipReason"); sb.appendLine(); continue
            }
            val rs = rows.filter { it.config == key }

            sb.appendLine("| | Voice | Text | All |")
            sb.appendLine("|---|---|---|---|")
            val voice = rs.filter { it.sample.meta.modality == Modality.VOICE_NOTE }
            val text = rs.filter { it.sample.meta.modality == Modality.TEXT }
            sb.appendLine("| Order-level accuracy | ${pct(voice) { it.score.orderCorrect }} | ${pct(text) { it.score.orderCorrect }} | ${pct(rs) { it.score.orderCorrect }} |")
            sb.appendLine("| Intent accuracy | ${pct(voice) { it.score.intentCorrect }} | ${pct(text) { it.score.intentCorrect }} | ${pct(rs) { it.score.intentCorrect }} |")
            sb.appendLine("| Errors | ${voice.count { it.error != null }} | ${text.count { it.error != null }} | ${rs.count { it.error != null }} |")
            sb.appendLine()

            sb.appendLine("**Field-level accuracy**")
            sb.appendLine()
            sb.appendLine("| Field | Voice | Text |")
            sb.appendLine("|---|---|---|")
            val fieldNames = rs.flatMap { it.score.fields.keys }.distinct().sorted()
            for (f in fieldNames) sb.appendLine("| $f | ${field(voice, f)} | ${field(text, f)} |")
            sb.appendLine()

            sb.appendLine("**Latency (ms, warm models)**")
            sb.appendLine()
            sb.appendLine("| Stage | p50 | p95 |")
            sb.appendLine("|---|---|---|")
            fun lat(name: String, xs: List<Long>) =
                sb.appendLine("| $name | ${Metrics.percentile(xs, 50.0) ?: "-"} | ${Metrics.percentile(xs, 95.0) ?: "-"} |")
            lat("ffmpeg convert (voice)", voice.mapNotNull { it.convertMs })
            lat("listen (voice)", voice.mapNotNull { it.listenMs })
            lat("extract (voice)", voice.mapNotNull { it.extractMs })
            lat("extract (text)", text.mapNotNull { it.extractMs })
            lat("total (voice)", voice.map { it.totalMs })
            lat("total (text)", text.map { it.totalMs })
            sb.appendLine()

            sb.appendLine("**Confidence calibration** (does the score predict correctness? P1.4a / P4.2)")
            sb.appendLine()
            sb.appendLine("| Band | Samples | Order-level accuracy |")
            sb.appendLine("|---|---|---|")
            for (band in Metrics.bands) {
                val inBand = rs.filter { it.confidence != null && Metrics.band(it.confidence) == band }
                sb.appendLine("| $band | ${inBand.size} | ${pct(inBand) { it.score.orderCorrect }} |")
            }
            sb.appendLine()

            val failures = rs.filter { !it.score.orderCorrect }
            if (failures.isNotEmpty()) {
                sb.appendLine("**Failures**")
                sb.appendLine()
                for (r in failures) {
                    sb.appendLine("- `${r.sample.meta.id}` (${r.sample.meta.modality}, conf ${r.confidence?.let { "%.2f".format(it) } ?: "-"})")
                    r.transcript?.let { sb.appendLine("  - heard: \"$it\"") }
                    sb.appendLine("  - expected: ${brief(r.sample.meta.expected)}")
                    sb.appendLine("  - got: ${r.intent?.let { brief(it) } ?: "nothing"}${r.error?.let { " ($it)" } ?: ""}")
                }
                sb.appendLine()
            }
        }
        Files.writeString(path, sb.toString())
    }

    private fun pct(rows: List<EvalRow>, ok: (EvalRow) -> Boolean): String =
        if (rows.isEmpty()) "-" else "%.0f%% (%d/%d)".format(100.0 * rows.count(ok) / rows.size, rows.count(ok), rows.size)

    private fun field(rows: List<EvalRow>, name: String): String {
        val c = rows.mapNotNull { it.score.fields[name] }.fold(FieldCount(0, 0)) { a, b -> a + b }
        return if (c.total == 0) "-" else "%.0f%% (%d/%d)".format(100.0 * c.correct / c.total, c.correct, c.total)
    }

    private fun brief(e: Expected) = "${e.intent} " +
        e.items.joinToString("; ") { "${it.qty}x ${it.productId} ${it.variant ?: "?"} ${it.size ?: "?"}" } +
        (e.delivery.location?.let { " @ $it" } ?: "")

    private fun brief(i: com.orderassistant.intent.CustomerIntent) = "${i.intent} " +
        i.items.joinToString("; ") { "${it.qty}x ${it.productId} ${it.options.joinToString("/").ifEmpty { "?" }} ${it.size ?: "?"}" } +
        (i.deliveryLocation?.let { " @ $it" } ?: "")
}
