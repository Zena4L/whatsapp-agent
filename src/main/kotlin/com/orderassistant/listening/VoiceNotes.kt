package com.orderassistant.listening

import com.orderassistant.catalog.Catalog

import com.orderassistant.shop.ShopContext
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.util.UUID

/** P4.1: how voice notes are listened to in the app (the eval has its own settings). Values live in application.yml. */
@ConfigurationProperties("app.voice")
data class VoiceProperties(
    /** Off: customers are asked to type instead. */
    val enabled: Boolean,
    val baseUrl: String,
    /** An audio-capable Ollama model; use the -8k alias (CLAUDE.md). */
    val model: String,
    val numCtx: Int,
    /** Larger notes are not listened to. */
    val maxBytes: Long,
    /** The console test chat stops recording after this long. */
    val maxSeconds: Int,
)

@Configuration
@Profile("!eval")
@EnableConfigurationProperties(VoiceProperties::class)
class ListeningConfig {
    @Bean
    fun listener(props: VoiceProperties): Listener = OllamaAudioListener(props.baseUrl, props.model, ListenerMode.CHAT, props.numCtx)
}

/** Why a voice note gave no usable text; each gets its own reply (ReplyComposer). */
enum class VoiceProblem { OFF, TOO_LONG, NO_SPEECH }

/** What was heard in one voice note. [transcript] is null when nothing usable came back, with the [problem]. */
data class Heard(val transcript: String?, val listenMs: Long, val problem: VoiceProblem? = null)

/** The listener couldn't be reached or failed (Ollama down, ffmpeg missing): retry later, don't blame the customer. */
class VoiceUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * P4.1: turns a customer's voice note into text and keeps it with the message. The transcript is stored on
 * audio_asset (one row per message, with the file's sha256 and size) and copied into message_log.text, so the
 * conversation history, the inbox and the test chat all read it like a typed message. The audio itself is not kept
 * yet (P4.5).
 *
 * Listening runs outside any transaction (it can take seconds; a held connection would drain the pool), and a retry
 * of the same message reuses what was heard the first time instead of listening again.
 */
@Service
@Profile("!eval")
class VoiceNotes(
    private val listener: Listener,
    private val jdbc: JdbcClient,
    private val props: VoiceProperties,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val enabled: Boolean get() = props.enabled
    val maxSeconds: Int get() = props.maxSeconds
    val maxBytes: Long get() = props.maxBytes

    /** What was already heard for this message (a retried turn), or null if it hasn't been listened to yet. */
    fun heardBefore(messageLogId: UUID): Heard? = tx.execute {
        jdbc.sql("SELECT transcript FROM audio_asset WHERE message_log_id = :m")
            .param("m", messageLogId).query { rs, _ -> Heard(rs.getString("transcript"), 0) }.list().firstOrNull()
            ?.let { if (it.transcript == null) it.copy(problem = VoiceProblem.NO_SPEECH) else it }
    }

    /**
     * Listens to [audio] and saves the result. Throws [VoiceUnavailableException] when the listener itself failed,
     * so the caller can retry rather than tell the customer their note was unclear.
     */
    fun hear(
        businessId: UUID, messageLogId: UUID, mediaId: String, mimeType: String?, audio: ByteArray, hint: String?,
        /** P9.5a: Billing.voiceAllowed for this shop (plan has voice and the seller's switch is on). */
        allowed: Boolean = true,
    ): Heard {
        if (!props.enabled || !allowed) return Heard(null, 0, VoiceProblem.OFF)
        val heard = when {
            audio.isEmpty() -> Heard(null, 0, VoiceProblem.NO_SPEECH)
            audio.size > props.maxBytes -> Heard(null, 0, VoiceProblem.TOO_LONG)
            // SEC.8: only audio types we know go to ffmpeg at all.
            !AudioConverter.acceptedType(mimeType) -> Heard(null, 0, VoiceProblem.NO_SPEECH)
            else -> {
                val result = try {
                    listener.listen(audio, hint)
                } catch (e: Exception) {
                    // A file ffmpeg can't read stays unreadable: answer "couldn't make it out" instead of retrying.
                    if (generateSequence<Throwable>(e) { it.cause }.any { it is AudioConversionException && "timed out" !in (it.message ?: "") }) {
                        return Heard(null, 0, VoiceProblem.NO_SPEECH).also { save(businessId, messageLogId, mediaId, mimeType, audio, it) }
                    }
                    throw VoiceUnavailableException("Could not listen to voice note $messageLogId: ${e.message}", e)
                }
                val text = clean(result.text)
                Heard(text, result.convertMs + result.listenMs, if (text == null) VoiceProblem.NO_SPEECH else null)
            }
        }
        save(businessId, messageLogId, mediaId, mimeType, audio, heard)
        log.info("Voice note {} heard in {} ms: {}", messageLogId, heard.listenMs, heard.transcript?.let { "${it.length} chars" } ?: "nothing (${heard.problem})")
        return heard
    }

    private fun save(businessId: UUID, messageLogId: UUID, mediaId: String, mimeType: String?, audio: ByteArray, heard: Heard) {
        tx.executeWithoutResult {
            jdbc.sql(
                """
                INSERT INTO audio_asset (id, business_id, message_log_id, media_id, mime_type, sha256, size_bytes, transcript)
                VALUES (:id, :b, :m, :media, :mime, :sha, :size, :t)
                ON CONFLICT (message_log_id) DO NOTHING
                """.trimIndent(),
            ).param("id", UUID.randomUUID()).param("b", businessId).param("m", messageLogId).param("media", mediaId)
                .param("mime", mimeType?.take(100)).param("sha", sha256(audio)).param("size", audio.size.toLong()).param("t", heard.transcript).update()
            if (heard.transcript != null) {
                jdbc.sql("UPDATE message_log SET text = :t WHERE id = :id AND text IS NULL")
                    .param("t", heard.transcript).param("id", messageLogId).update()
            }
        }
    }

    companion object {
        /** The model sometimes wraps the transcript in quotes or adds a label; no speech comes back as [OllamaAudioListener.NO_SPEECH]. */
        fun clean(raw: String): String? {
            if (raw.contains(OllamaAudioListener.NO_SPEECH, ignoreCase = true)) return null
            val t = raw.trim()
                .removePrefix("Transcript:").removePrefix("transcript:").trim()
                .trim('"', '“', '”', '\'')
                .trim()
            return t.takeIf { it.isNotEmpty() && it.any(Char::isLetterOrDigit) }
        }

        /** Vocabulary hint for the listener: the shop's own product words and delivery areas, at most [maxTerms] of them. */
        fun hint(shop: ShopContext, maxTerms: Int = 60): String? {
            val products = shop.products.flatMap { p -> listOf(p.name) + p.aliases + p.options.flatMap { o -> o.values.filter(Catalog::isWordy) } }
                .map(String::trim).filter(String::isNotEmpty).distinctBy(String::lowercase)
            val places = shop.zones.flatMap { listOf(it.name) + it.aliases }
                .map(String::trim).filter(String::isNotEmpty).distinctBy(String::lowercase)
            if (products.isEmpty() && places.isEmpty()) return null
            val p = products.take(maxTerms * 2 / 3)
            val pl = places.take(maxTerms - p.size)
            return buildString {
                if (p.isNotEmpty()) append("Products: ${p.joinToString(", ")}.")
                if (pl.isNotEmpty()) { if (isNotEmpty()) append(' '); append("Places: ${pl.joinToString(", ")}.") }
            }
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
