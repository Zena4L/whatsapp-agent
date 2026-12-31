package com.orderassistant.eval

import com.orderassistant.intent.IntentType
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText

enum class Modality { VOICE_NOTE, TEXT }

data class ExpectedItem(val productId: String, val variant: String?, val size: String?, val qty: Int)
data class ExpectedDelivery(val location: String? = null, val time: String? = null)
data class Expected(
    val intent: IntentType,
    val items: List<ExpectedItem> = emptyList(),
    val delivery: ExpectedDelivery = ExpectedDelivery(),
)
data class Consent(val given: Boolean, val date: String? = null, val method: String? = null)
data class SampleMeta(
    val id: String,
    val modality: Modality,
    val consent: Consent,
    val expected: Expected,
    val language_mix: List<String> = emptyList(),
    val synthetic: Boolean = false,
    val contains_pii: Boolean = false,
)

/** One sample on disk: eval/<set>/<id>/{meta.json, audio.ogg | text.txt}. */
data class EvalSample(val meta: SampleMeta, val dir: Path) {
    val audioFile: Path get() = dir.resolve("audio.ogg")
    val text: String? get() = dir.resolve("text.txt").takeIf { it.exists() }?.readText()?.trim()

    companion object {
        private val mapper = jacksonObjectMapper()

        /** Loads every sample under [root]. Samples without consent are skipped, never scored. */
        fun loadAll(root: Path): List<EvalSample> =
            Files.list(root).use { stream ->
                stream.filter { it.isDirectory() && it.resolve("meta.json").exists() }
                    .sorted()
                    .map { EvalSample(mapper.readValue<SampleMeta>(it.resolve("meta.json").toFile()), it) }
                    .toList()
            }.filter { it.meta.consent.given }
                .onEach { require(it.meta.id == it.dir.name) { "meta.json id ${it.meta.id} != folder ${it.dir.name}" } }
    }
}
