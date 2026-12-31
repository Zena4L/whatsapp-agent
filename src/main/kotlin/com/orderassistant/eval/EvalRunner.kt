package com.orderassistant.eval

import com.embabel.agent.api.common.Ai
import com.orderassistant.catalog.Catalog
import com.orderassistant.intent.CatalogResolver
import com.orderassistant.intent.ConfidenceScorer
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentExtractor
import com.orderassistant.listening.OllamaAudioListener
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

/** One sample run through one config. */
data class EvalRow(
    val config: String,
    val sample: EvalSample,
    val transcript: String?,
    val intent: CustomerIntent?,
    val confidence: Double?,
    val score: SampleScore,
    val convertMs: Long?,
    val listenMs: Long?,
    val extractMs: Long?,
    val totalMs: Long,
    val error: String?,
)

/**
 * P1.5: runs every sample through every selected config and writes eval/results/<timestamp>.{csv,md}.
 * Start with ./eval/run (profile "eval", shell disabled).
 */
@Component
@Profile("eval")
@EnableConfigurationProperties(EvalProperties::class)
class EvalRunner(
    private val props: EvalProperties,
    private val ai: Ai,
    private val context: ConfigurableApplicationContext,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)
    private val confidenceScorer = ConfidenceScorer()
    private val resolver = CatalogResolver()

    override fun run(args: ApplicationArguments) {
        val code = try {
            execute(); 0
        } catch (e: Exception) {
            log.error("Eval failed", e); 1
        }
        exitProcess(org.springframework.boot.SpringApplication.exit(context, { code }))
    }

    private fun execute() {
        val catalog = Catalog.load(Path.of(props.catalog))
        val samples = EvalSample.loadAll(Path.of(props.data))
        val available = availableModels()
        val selected = props.run.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val rows = mutableListOf<EvalRow>()
        val skipped = mutableMapOf<String, String>()

        for (key in selected) {
            val config = props.configs[key] ?: error("Unknown eval config '$key'. Known: ${props.configs.keys}")
            val missing = listOf(config.listenerModel, config.extractorModel).filter { m -> available.none { it == m || it == "$m:latest" } }
            if (missing.isNotEmpty()) {
                skipped[key] = "model(s) not pulled: ${missing.joinToString()}"
                log.warn("Skipping config {}: {}", key, skipped[key]); continue
            }
            val listener = OllamaAudioListener(props.ollamaBaseUrl, config.listenerModel, config.listenerMode, props.numCtx)
            val extractor = IntentExtractor(config.extractorModel)
            warmUp(config, listener, extractor, catalog, samples)
            log.info("Running config {} ({}) on {} samples", key, config.description, samples.size)
            for (sample in samples) {
                rows += runOne(key, config, sample, listener, extractor, catalog)
                    .also { log.info("{} {} order={} {}ms", key, sample.meta.id, it.score.orderCorrect, it.totalMs) }
            }
        }

        val outDir = Path.of(props.out).also { Files.createDirectories(it) }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val csv = outDir.resolve("$stamp.csv")
        val md = outDir.resolve("$stamp.md")
        ReportWriter.writeCsv(csv, rows)
        ReportWriter.writeSummary(md, rows, props, selected, skipped, samples)
        log.info("Wrote {} and {}", csv, md)
        println("\n" + Files.readString(md))
    }

    private fun runOne(
        key: String, config: RunConfig, sample: EvalSample,
        listener: OllamaAudioListener, extractor: IntentExtractor, catalog: Catalog,
    ): EvalRow {
        val t0 = System.nanoTime()
        var transcript: String? = null
        var convertMs: Long? = null
        var listenMs: Long? = null
        var extractMs: Long? = null
        var intent: CustomerIntent? = null
        var error: String? = null
        try {
            val text = when (sample.meta.modality) {
                Modality.TEXT -> sample.text ?: error("no text.txt")
                Modality.VOICE_NOTE -> {
                    require(Files.exists(sample.audioFile)) { "no audio.ogg (run eval/scripts/make-synthetic-audio.sh)" }
                    val heard = listener.listen(Files.readAllBytes(sample.audioFile), catalog.vocabularyHint().takeIf { config.listenerHint })
                    convertMs = heard.convertMs; listenMs = heard.listenMs
                    heard.text.also { transcript = it }
                }
            }
            val e0 = System.nanoTime()
            intent = resolver.resolve(extractor.extract(text, catalog, ai), catalog)
            extractMs = (System.nanoTime() - e0) / 1_000_000
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}: ${e.message?.take(300)}"
            log.warn("{} {} failed: {}", key, sample.meta.id, error)
        }
        val totalMs = (System.nanoTime() - t0) / 1_000_000
        return EvalRow(
            config = key, sample = sample, transcript = transcript, intent = intent,
            confidence = intent?.let { confidenceScorer.score(it, catalog) },
            score = Scorer.score(sample.meta.expected, intent),
            convertMs = convertMs, listenMs = listenMs, extractMs = extractMs, totalMs = totalMs, error = error,
        )
    }

    /** Loads the models (extractor first, then listener; see docs/SETUP.md) so timings exclude cold starts. */
    private fun warmUp(config: RunConfig, listener: OllamaAudioListener, extractor: IntentExtractor, catalog: Catalog, samples: List<EvalSample>) {
        runCatching { extractor.extract("hello", catalog, ai) }.onFailure { log.warn("Extractor warm-up failed: {}", it.message) }
        samples.firstOrNull { it.meta.modality == Modality.VOICE_NOTE && Files.exists(it.audioFile) }?.let {
            runCatching { listener.listen(Files.readAllBytes(it.audioFile)) }.onFailure { e -> log.warn("Listener warm-up failed: {}", e.message) }
        }
    }

    private fun availableModels(): List<String> {
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("${props.ollamaBaseUrl}/api/tags")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        return jacksonObjectMapper().readValue<TagsResponse>(response.body()).models.map { it.name }
    }
}

internal data class TagModel(val name: String = "")
internal data class TagsResponse(val models: List<TagModel> = emptyList())
