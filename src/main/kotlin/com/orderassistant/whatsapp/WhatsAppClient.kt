package com.orderassistant.whatsapp

import org.slf4j.LoggerFactory
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

data class ReplyButton(val id: String, val title: String)
data class ListRow(val id: String, val title: String, val description: String? = null)
data class ListSection(val title: String, val rows: List<ListRow>)

/** Thrown when the Graph API rejects a call. [retryable] errors were retried before this was thrown. */
class WhatsAppApiException(
    message: String,
    val httpStatus: Int,
    val errorCode: Int?,
    val retryable: Boolean,
) : RuntimeException(message)

/**
 * A send failed in a way that leaves it unknown whether Meta accepted it (e.g. the response timed out).
 * It is not retried, at any level, because a retry could deliver the same message twice.
 */
class WhatsAppDeliveryUnknownException(message: String, cause: Throwable) : RuntimeException(message, cause)

/** WhatsApp's largest audio file; the default cap for [WhatsAppClient.downloadMedia]. */
const val MAX_MEDIA_BYTES: Long = 16L * 1024 * 1024

/** The media is bigger than the caller will take; nothing more than the limit was read. Not worth retrying. */
class MediaTooLargeException(val limit: Long) : RuntimeException("Media is larger than $limit bytes")

/**
 * P2.5: WhatsApp Cloud API client: send text, buttons, lists, templates and audio; upload/download media;
 * mark as read with typing indicator. Retries 429/5xx/network errors with exponential backoff.
 * Sending a message is not idempotent, so a send is retried only when Meta certainly did not accept it
 * (rate limit, 5xx, or the connection never opened); otherwise it throws [WhatsAppDeliveryUnknownException].
 */
class WhatsAppClient(
    private val props: WhatsAppProperties,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    /** The business's own access token for a phone number id (Phase S, G1); null falls back to the global token. */
    private val tokenFor: (phoneNumberId: String) -> String? = { null },
) : MessageSender {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = jacksonObjectMapper()

    /** Returns the wamid of the sent message. */
    override fun sendText(phoneNumberId: String, to: String, body: String, replyTo: String?): String =
        sendMessage(phoneNumberId, to, "text", mapOf("body" to body, "preview_url" to false), replyTo)

    override fun sendButtons(phoneNumberId: String, to: String, body: String, buttons: List<ReplyButton>): String {
        require(buttons.size in 1..3) { "WhatsApp allows 1-3 reply buttons" }
        require(buttons.all { it.title.length <= 20 }) { "Button titles are limited to 20 characters" }
        return sendMessage(
            phoneNumberId, to, "interactive",
            mapOf(
                "type" to "button",
                "body" to mapOf("text" to body),
                "action" to mapOf("buttons" to buttons.map { mapOf("type" to "reply", "reply" to mapOf("id" to it.id, "title" to it.title)) }),
            ),
        )
    }

    override fun sendBodyTemplate(phoneNumberId: String, to: String, name: String, language: String, params: List<String>): String =
        sendTemplate(phoneNumberId, to, name, language,
            listOf(mapOf("type" to "body", "parameters" to params.map { mapOf("type" to "text", "text" to it) })))

    override fun sendList(phoneNumberId: String, to: String, body: String, buttonLabel: String, sections: List<ListSection>): String {
        require(sections.sumOf { it.rows.size } in 1..10) { "WhatsApp lists allow 1-10 rows" }
        return sendMessage(
            phoneNumberId, to, "interactive",
            mapOf(
                "type" to "list",
                "body" to mapOf("text" to body),
                "action" to mapOf(
                    "button" to buttonLabel,
                    "sections" to sections.map { s ->
                        mapOf("title" to s.title, "rows" to s.rows.map { r ->
                            buildMap { put("id", r.id); put("title", r.title); r.description?.let { put("description", it) } }
                        })
                    },
                ),
            ),
        )
    }

    fun sendTemplate(phoneNumberId: String, to: String, name: String, languageCode: String, components: List<Map<String, Any?>> = emptyList()): String =
        sendMessage(
            phoneNumberId, to, "template",
            buildMap {
                put("name", name); put("language", mapOf("code" to languageCode))
                if (components.isNotEmpty()) put("components", components)
            },
        )

    /** Sends uploaded audio. For a voice-note bubble the media must be Ogg/Opus mono (P4.6). */
    fun sendAudio(phoneNumberId: String, to: String, mediaId: String): String =
        sendMessage(phoneNumberId, to, "audio", mapOf("id" to mediaId))

    /** Marks a message read and shows the typing indicator (P4.3). */
    fun markReadWithTyping(phoneNumberId: String, waMessageId: String) {
        post(
            url("$phoneNumberId/messages"),
            mapOf(
                "messaging_product" to "whatsapp", "status" to "read", "message_id" to waMessageId,
                "typing_indicator" to mapOf("type" to "text"),
            ),
            phoneNumberId = phoneNumberId,
        )
    }

    /** Uploads media and returns its media id. */
    fun uploadMedia(phoneNumberId: String, bytes: ByteArray, mimeType: String, filename: String): String {
        val boundary = "----oa" + UUID.randomUUID()
        val parts = listOf(
            part(boundary, "messaging_product", "whatsapp"),
            part(boundary, "type", mimeType),
            ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n" +
                "Content-Type: $mimeType\r\n\r\n").toByteArray() + bytes + "\r\n".toByteArray(),
            "--$boundary--\r\n".toByteArray(),
        )
        val response = execute {
            authorized(HttpRequest.newBuilder(url("$phoneNumberId/media")), phoneNumberId)
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .POST(HttpRequest.BodyPublishers.ofByteArrays(parts)).build()
        }
        return mapper.readValue<IdResponse>(response.body()).id
    }

    /**
     * Checks that [token] controls [phoneNumberId] (SEC.8): Meta answers `GET /{id}` only for a token with access to
     * that number. Returns the number as Meta shows it, or throws [WhatsAppApiException] (not retried: 4xx).
     */
    fun verifyNumber(phoneNumberId: String, token: String): VerifiedNumber {
        require(token.isNotBlank()) { "A token is needed to check the number" }
        val response = execute {
            HttpRequest.newBuilder(url("$phoneNumberId?fields=id,display_phone_number,verified_name"))
                .timeout(props.requestTimeout).header("Authorization", "Bearer $token").GET().build()
        }
        val number = mapper.readValue<VerifiedNumber>(response.body())
        if (number.id != phoneNumberId) throw WhatsAppApiException("Meta answered for a different number", 200, null, false)
        return number
    }

    /**
     * Downloads media, reading at most [maxBytes] (WhatsApp's own limit for audio is 16 MB). Throws
     * [MediaTooLargeException] past the limit, and logs a file whose SHA-256 differs from the one Meta reported.
     */
    fun downloadMedia(mediaId: String, phoneNumberId: String? = null, maxBytes: Long = MAX_MEDIA_BYTES): DownloadedMedia {
        val meta = mapper.readValue<MediaUrlResponse>(
            execute { authorized(HttpRequest.newBuilder(url(mediaId)), phoneNumberId).GET().build() }.body(),
        )
        if (meta.fileSize != null && meta.fileSize > maxBytes) throw MediaTooLargeException(maxBytes)
        val mediaUri = URI.create(meta.url)
        // SEC.8: the token goes only to Meta's own media hosts (a dev setup with a fake Graph API lists its own).
        if (!mediaHostAllowed(mediaUri)) throw WhatsAppApiException("Media URL is not on a Meta host: ${mediaUri.host}", 200, null, false)
        val bytes = executeBytes(maxBytes) { authorized(HttpRequest.newBuilder(mediaUri), phoneNumberId).GET().build() }
        if (!meta.sha256.isNullOrBlank() && !sha256Matches(bytes, meta.sha256)) {
            // Logged, not refused: Meta documents the field only loosely (hex or base64), and refusing would retry for nothing.
            log.warn("Media {} does not match the SHA-256 Meta reported", mediaId)
        }
        return DownloadedMedia(bytes, meta.mimeType, meta.sha256)
    }

    private fun sendMessage(phoneNumberId: String, to: String, type: String, content: Map<String, Any?>, replyTo: String? = null): String {
        val body = buildMap<String, Any?> {
            put("messaging_product", "whatsapp")
            put("recipient_type", "individual")
            put("to", to)
            put("type", type)
            put(type, content)
            replyTo?.let { put("context", mapOf("message_id" to it)) }
        }
        val response = mapper.readValue<SendResponse>(post(url("$phoneNumberId/messages"), body, idempotent = false, phoneNumberId = phoneNumberId).body())
        return response.messages.firstOrNull()?.id ?: throw WhatsAppApiException("No message id in response", 200, null, false)
    }

    private fun post(uri: URI, body: Any, idempotent: Boolean = true, phoneNumberId: String? = null): HttpResponse<String> = execute(idempotent) {
        authorized(HttpRequest.newBuilder(uri), phoneNumberId)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build()
    }

    private fun mediaHostAllowed(uri: URI): Boolean {
        val host = uri.host?.lowercase() ?: return false
        if (uri.scheme == "http" && props.extraMediaHosts.contains(host)) return true
        return uri.scheme == "https" && (MEDIA_HOSTS.any { host == it || host.endsWith(".$it") } || props.extraMediaHosts.contains(host))
    }

    private fun url(path: String): URI {
        check(props.graphApiVersion.isNotBlank()) { "app.whatsapp.graph-api-version is not set (WHATSAPP_GRAPH_API_VERSION)" }
        return URI.create("${props.graphBaseUrl.trimEnd('/')}/${props.graphApiVersion}/$path")
    }

    /**
     * Uses the business's own token for [phoneNumberId] when it has one, else the global token. [tokenFor] throws for a
     * seller-connected number without its own token (SEC.8), so such a number never sends with the platform's token.
     */
    private fun authorized(builder: HttpRequest.Builder, phoneNumberId: String? = null): HttpRequest.Builder {
        val token = phoneNumberId?.let(tokenFor)?.takeIf { it.isNotBlank() } ?: props.accessToken
        check(token.isNotBlank()) { "No access token for $phoneNumberId and app.whatsapp.access-token is not set (WHATSAPP_ACCESS_TOKEN)" }
        return builder.timeout(props.requestTimeout).header("Authorization", "Bearer $token")
    }

    private fun execute(idempotent: Boolean = true, request: () -> HttpRequest): HttpResponse<String> =
        withRetry(idempotent) { http.send(request(), HttpResponse.BodyHandlers.ofString()).also { check(it.statusCode(), it.body()) } }

    private fun sha256Matches(bytes: ByteArray, expected: String): Boolean {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = digest.joinToString("") { "%02x".format(it) }
        return expected.equals(hex, ignoreCase = true) || expected == java.util.Base64.getEncoder().encodeToString(digest)
    }

    private fun executeBytes(maxBytes: Long, request: () -> HttpRequest): ByteArray =
        withRetry {
            val r = http.send(request(), HttpResponse.BodyHandlers.ofInputStream())
            r.body().use { input ->
                val bytes = readWithDeadline(input, (maxBytes + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                check(r.statusCode(), String(bytes.take(500).toByteArray()))
                if (bytes.size > maxBytes) throw MediaTooLargeException(maxBytes)
                bytes
            }
        }

    /** Reads at most [limit] bytes, giving up after [WhatsAppProperties.downloadDeadline] in all (a slow sender can't hold a worker). */
    private fun readWithDeadline(input: java.io.InputStream, limit: Int): ByteArray {
        val deadline = System.nanoTime() + props.downloadDeadline.toNanos()
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            if (System.nanoTime() > deadline) throw java.net.http.HttpTimeoutException("Media download took longer than ${props.downloadDeadline.toSeconds()} s")
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun <T> withRetry(idempotent: Boolean = true, call: () -> T): T {
        var attempt = 1
        var backoff = props.initialBackoff.toMillis()
        while (true) {
            try {
                return call()
            } catch (e: Exception) {
                // The connection never opened, so the request cannot have reached Meta.
                val neverSent = e is ConnectException || e is HttpConnectTimeoutException
                if (!idempotent && e is IOException && !neverSent) {
                    throw WhatsAppDeliveryUnknownException("Send outcome unknown: ${e.javaClass.simpleName}: ${e.message}", e)
                }
                val retryable = (e is WhatsAppApiException && e.retryable) || e is IOException
                if (!retryable || attempt >= props.maxAttempts) throw e
                log.warn("WhatsApp call failed (attempt {}/{}), retrying in {} ms: {}", attempt, props.maxAttempts, backoff, e.message)
                sleeper(backoff)
                backoff *= 2
                attempt++
            }
        }
    }

    private fun check(status: Int, body: String) {
        if (status in 200..299) return
        val error = runCatching { mapper.readValue<GraphErrorResponse>(body).error }.getOrNull()
        // 130429 = throughput limit; 131048/131056 = spam/pair rate limits (back off)
        val rateLimited = status == 429 || error?.code in setOf(4, 80007, 130429, 131048, 131056)
        throw WhatsAppApiException(
            "Graph API $status: ${error?.message ?: body.take(300)} (code ${error?.code}, trace ${error?.fbtraceId})",
            status, error?.code, retryable = rateLimited || status >= 500,
        )
    }

    private fun part(boundary: String, name: String, value: String) =
        "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()
}

/** Meta's answer for a phone number id, from [WhatsAppClient.verifyNumber]. */
data class VerifiedNumber(
    val id: String = "",
    @param:com.fasterxml.jackson.annotation.JsonProperty("display_phone_number") val displayPhoneNumber: String? = null,
    @param:com.fasterxml.jackson.annotation.JsonProperty("verified_name") val verifiedName: String? = null,
)

/** Hosts Meta serves WhatsApp media from; the access token is sent only to these. */
private val MEDIA_HOSTS = listOf("fbsbx.com", "facebook.com", "fbcdn.net", "whatsapp.net")

data class DownloadedMedia(val bytes: ByteArray, val mimeType: String?, val sha256: String?)

internal data class SentMessage(val id: String = "")
internal data class SendResponse(val messages: List<SentMessage> = emptyList())
internal data class IdResponse(val id: String = "")
internal data class MediaUrlResponse(
    val url: String = "",
    @param:com.fasterxml.jackson.annotation.JsonProperty("mime_type") val mimeType: String? = null,
    val sha256: String? = null,
    @param:com.fasterxml.jackson.annotation.JsonProperty("file_size") val fileSize: Long? = null,
)
internal data class GraphError(
    val message: String? = null,
    val type: String? = null,
    val code: Int? = null,
    @param:com.fasterxml.jackson.annotation.JsonProperty("error_subcode") val errorSubcode: Int? = null,
    @param:com.fasterxml.jackson.annotation.JsonProperty("fbtrace_id") val fbtraceId: String? = null,
)
internal data class GraphErrorResponse(val error: GraphError? = null)
