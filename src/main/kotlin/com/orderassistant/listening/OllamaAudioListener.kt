package com.orderassistant.listening

import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.UUID

enum class ListenerMode {
    /** Native /api/chat with the audio attached and instructions (default: honours vocabulary hints). */
    CHAT,

    /** OpenAI-compatible /v1/audio/transcriptions (ignores hints in our tests; kept for comparison). */
    TRANSCRIPTIONS,
}

/**
 * Listener backed by an Ollama audio-capable model (e.g. gemma4:e4b).
 * Use the 8k-context model aliases (the .Modelfile files in ollama/) so the model doesn't evict others.
 */
class OllamaAudioListener(
    private val baseUrl: String,
    private val model: String,
    private val mode: ListenerMode = ListenerMode.CHAT,
    private val numCtx: Int = 8192,
    private val converter: AudioConverter = AudioConverter(),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
) : Listener {

    override val name: String = "ollama:$model:${mode.name.lowercase()}"

    private val mapper = jacksonObjectMapper()

    override fun listen(audio: ByteArray, hint: String?): ListenResult {
        val t0 = System.nanoTime()
        val wav = converter.toWav16kMono(audio)
        val t1 = System.nanoTime()
        val text = when (mode) {
            ListenerMode.CHAT -> viaChat(wav, instructions(hint))
            ListenerMode.TRANSCRIPTIONS -> viaTranscriptions(wav, hint)
        }.trim()
        val t2 = System.nanoTime()
        return ListenResult(text = text, convertMs = (t1 - t0) / 1_000_000, listenMs = (t2 - t1) / 1_000_000)
    }

    private fun viaChat(wav: ByteArray, prompt: String): String {
        val body = mapOf(
            "model" to model,
            "stream" to false,
            "think" to false,
            "options" to mapOf("temperature" to 0, "num_ctx" to numCtx),
            "messages" to listOf(
                mapOf(
                    "role" to "user",
                    "content" to prompt,
                    // Ollama passes audio to audio-capable models through the images field.
                    "images" to listOf(Base64.getEncoder().encodeToString(wav)),
                ),
            ),
        )
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/api/chat"))
            .timeout(Duration.ofSeconds(120))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build()
        val response = send(request)
        return mapper.readValue<ChatResponse>(response).message.content
    }

    private fun viaTranscriptions(wav: ByteArray, hint: String?): String {
        val boundary = "----oa" + UUID.randomUUID()
        val parts = buildList {
            add(textPart(boundary, "model", model))
            if (hint != null) add(textPart(boundary, "prompt", hint))
            add(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n" +
                    "Content-Type: audio/wav\r\n\r\n").toByteArray() + wav + "\r\n".toByteArray(),
            )
            add("--$boundary--\r\n".toByteArray())
        }
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/audio/transcriptions"))
            .timeout(Duration.ofSeconds(120))
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArrays(parts))
            .build()
        return mapper.readValue<TranscriptionResponse>(send(request)).text
    }

    private fun send(request: HttpRequest): String {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) {
            throw ListenerException("Ollama ${request.uri().path} returned ${response.statusCode()}: ${response.body().take(500)}")
        }
        return response.body()
    }

    private fun textPart(boundary: String, name: String, value: String) =
        "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()

    companion object {
        /** What the listener returns for a note with no speech in it (see [VoiceNotes.clean]). */
        const val NO_SPEECH = "[no speech]"

        /**
         * Tested live (P4.1) on tone, noise and silence: without the no-speech rule the model listed the hint's
         * products as if ordered. Any example phrase in here ("I want 3 ...") leaks into silent notes the same way,
         * so there are none. "Write numbers as digits" was dropped too: it merged "the bob, 12 inch" into "112 inch". A separate
         * "is anyone speaking? yes/no" call was tried too and dropped: it said "no" to 5 of the 10 eval samples.
         */
        fun instructions(hint: String?): String = buildString {
            append("Transcribe this WhatsApp voice note from a customer of a shop in Ghana, word for word. ")
            append("If there is no clear human speech in it (silence, noise, music or a tone), reply exactly $NO_SPEECH. ")
            append("Never add words that were not spoken. ")
            append("The speaker may mix English, Twi and Ghanaian Pidgin; write Twi words in standard Twi spelling. ")
            if (!hint.isNullOrBlank()) append("The word list below only helps with spelling; do not use it to fill in anything. Words that may appear: $hint ")
            append("Output only the transcript, nothing else.")
        }
    }
}

internal data class ChatMessage(val content: String = "")
internal data class ChatResponse(val message: ChatMessage = ChatMessage())
internal data class TranscriptionResponse(val text: String = "")

class ListenerException(message: String) : RuntimeException(message)
