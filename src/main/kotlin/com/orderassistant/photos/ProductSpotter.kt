package com.orderassistant.photos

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
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.UUID

/** Phase C.7: how customers' photos are matched to products. Values live in application.yml. */
@ConfigurationProperties("app.vision")
data class VisionProperties(
    /** Off: a customer's photo gets the "which one is it?" list straight away. */
    val enabled: Boolean,
    val baseUrl: String,
    /** A vision-capable Ollama model; use the -8k alias (CLAUDE.md). */
    val model: String,
    val numCtx: Int,
    /** Larger photos aren't downloaded. */
    val maxBytes: Long,
    /** At most this many product photos go to the model with the customer's photo. */
    val maxProducts: Int,
)

/** What the model said: the product it is sure of, and other possible ones. Codes are not checked yet. */
data class SpotAnswer(val code: String?, val sure: Boolean, val others: List<String>)

/** Looks at a customer's photo and the shop's product photos. */
fun interface Spotter {
    fun spot(customerJpeg: ByteArray, products: List<ProductPhoto>, unpictured: List<Pair<String, String>>, caption: String?): SpotAnswer
}

/** The match after code checks: [code] exists in the shop and the model was sure; [candidates] exist too, best first. */
data class PhotoMatch(val code: String?, val candidates: List<String>) {
    companion object {
        val NONE = PhotoMatch(null, emptyList())

        /** Only codes the shop has; a guess the model wasn't sure of becomes the first candidate. At most 3 candidates. */
        fun checked(answer: SpotAnswer, codes: Set<String>): PhotoMatch {
            val code = answer.code?.trim()?.takeIf { it in codes }
            val others = answer.others.map(String::trim).filter { it in codes && it != code }.distinct()
            return if (code != null && answer.sure) PhotoMatch(code, others.take(3))
            else PhotoMatch(null, (listOfNotNull(code) + others).distinct().take(3))
        }
    }
}

/** The photo or the vision model couldn't be reached: retry later, like a voice note (VoiceUnavailableException). */
class VisionUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Ollama /api/chat with the customer's photo first, then the product photos, and a JSON answer. */
class OllamaSpotter(
    private val baseUrl: String,
    private val model: String,
    private val numCtx: Int,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
) : Spotter {
    private val mapper = jacksonObjectMapper()

    override fun spot(customerJpeg: ByteArray, products: List<ProductPhoto>, unpictured: List<Pair<String, String>>, caption: String?): SpotAnswer {
        val b64 = Base64.getEncoder()
        val body = mapOf(
            "model" to model,
            "stream" to false,
            "think" to false,
            "options" to mapOf("temperature" to 0, "num_ctx" to numCtx),
            "format" to SCHEMA,
            "messages" to listOf(
                mapOf(
                    "role" to "user",
                    "content" to prompt(products, unpictured, caption),
                    "images" to (listOf(customerJpeg) + products.map { it.jpeg }).map(b64::encodeToString),
                ),
            ),
        )
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/api/chat"))
            .timeout(Duration.ofSeconds(120))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw VisionUnavailableException("Ollama /api/chat returned ${response.statusCode()}: ${response.body().take(300)}")
        val content = mapper.readTree(response.body()).path("message").path("content").asString()
        return parse(content)
    }

    companion object {
        private val SCHEMA = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "code" to mapOf("type" to "string"),
                "sure" to mapOf("type" to "boolean"),
                "others" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
            ),
            "required" to listOf("code", "sure", "others"),
        )

        /** The instructions: what each picture is, and the only codes allowed. The caption is the customer's words, quoted. */
        fun prompt(products: List<ProductPhoto>, unpictured: List<Pair<String, String>>, caption: String?): String = buildString {
            appendLine("You help a small shop on WhatsApp. Picture 1 is a photo a customer sent.")
            if (products.isNotEmpty()) {
                appendLine("The other pictures are the shop's products, in this order:")
                products.forEachIndexed { i, p -> appendLine("Picture ${i + 2}: ${p.code} (${p.name})") }
            }
            if (unpictured.isNotEmpty()) {
                appendLine("Products with no picture:")
                unpictured.forEach { (code, name) -> appendLine("- $code ($name)") }
            }
            caption?.takeIf { it.isNotBlank() }?.let { appendLine("The customer wrote: \"${it.take(200).replace("\"", "'")}\"") }
            appendLine()
            appendLine("Which product does the customer's photo show? Compare the kind of item, shape, colour and pattern.")
            appendLine("Answer with JSON: {\"code\": the product code, or \"NONE\" if it shows none of them, \"sure\": true only if you are sure,")
            appendLine("\"others\": other product codes it could be, best first}. Use only the codes listed above.")
        }

        fun parse(content: String): SpotAnswer {
            val node = runCatching { jacksonObjectMapper().readTree(content) }.getOrNull() ?: return SpotAnswer(null, false, emptyList())
            val code = node.path("code").asString(null)?.takeUnless { it.equals("NONE", ignoreCase = true) || it.isBlank() }
            val others = node.path("others").let { o -> if (o.isArray) (0 until o.size()).mapNotNull { o.get(it).asString(null) } else emptyList() }
            return SpotAnswer(code, node.path("sure").asBoolean(false), others)
        }
    }
}

@Configuration
@Profile("!eval")
@EnableConfigurationProperties(VisionProperties::class)
class VisionConfig {
    @Bean
    fun spotter(props: VisionProperties): Spotter = OllamaSpotter(props.baseUrl, props.model, props.numCtx)
}

/**
 * Phase C.7: matches a customer's photo to one of the shop's products and remembers the answer per message, so a
 * retried turn doesn't ask the model again. The photo itself is not kept, only its hash and size. The model runs
 * outside any transaction.
 */
@Service
@Profile("!eval")
class CustomerPhotos(
    private val spotter: Spotter,
    private val photos: PhotoRepository,
    private val jdbc: JdbcClient,
    private val props: VisionProperties,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val enabled: Boolean get() = props.enabled
    val maxBytes: Long get() = props.maxBytes

    fun matchedBefore(messageLogId: UUID): PhotoMatch? = tx.execute {
        jdbc.sql("SELECT product_code, candidates FROM photo_match WHERE message_log_id = :m").param("m", messageLogId)
            .query { rs, _ -> PhotoMatch(rs.getString("product_code"), (rs.getArray("candidates").array as Array<*>).map { it.toString() }) }
            .list().firstOrNull()
    }

    /** Matches [image] (any common format) against the shop's products. Throws [VisionUnavailableException] if the model failed. */
    fun match(shop: ShopContext, messageLogId: UUID, image: ByteArray, caption: String?): PhotoMatch {
        val businessId = shop.business.id
        val jpeg = PhotoResizer.toJpeg(image)
        val started = System.nanoTime()
        val match = when {
            !props.enabled || jpeg == null || shop.products.isEmpty() -> PhotoMatch.NONE
            else -> {
                val pictured = tx.execute { photos.forMatching(businessId, props.maxProducts) }.orEmpty()
                val pics = pictured.map { it.code }.toSet()
                val unpictured = shop.products.filter { it.code !in pics }.take(30).map { it.code to it.name }
                val answer = try {
                    spotter.spot(jpeg, pictured, unpictured, caption)
                } catch (e: VisionUnavailableException) {
                    throw e
                } catch (e: Exception) {
                    throw VisionUnavailableException("Could not look at photo $messageLogId: ${e.message}", e)
                }
                PhotoMatch.checked(answer, shop.products.map { it.code }.toSet())
            }
        }
        tx.executeWithoutResult {
            jdbc.sql(
                """
                INSERT INTO photo_match (message_log_id, business_id, sha256, size_bytes, product_code, candidates)
                VALUES (:m, :b, :sha, :size, :code, :c) ON CONFLICT (message_log_id) DO NOTHING
                """.trimIndent(),
            ).param("m", messageLogId).param("b", businessId).param("sha", PhotoResizer.sha256(image)).param("size", image.size.toLong())
                .param("code", match.code).param("c", match.candidates.toTypedArray()).update()
        }
        log.info("Photo {} matched in {} ms: {} (candidates {})", messageLogId, (System.nanoTime() - started) / 1_000_000, match.code ?: "not sure", match.candidates)
        return match
    }
}
