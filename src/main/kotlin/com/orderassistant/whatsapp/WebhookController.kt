package com.orderassistant.whatsapp

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.ObjectMapper

/**
 * P2.2: WhatsApp webhook. GET = Meta's verification handshake; POST = deliveries.
 * POST verifies the signature, stores the raw payload and returns 200 at once; [WebhookProcessor] does the work.
 */
@RestController
@RequestMapping("/webhooks/whatsapp")
@Profile("!eval")
class WebhookController(
    private val props: WhatsAppProperties,
    private val verifier: SignatureVerifier,
    private val events: WebhookEventRepository,
    private val mapper: ObjectMapper,
    private val settings: WebhookProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @GetMapping(produces = [MediaType.TEXT_PLAIN_VALUE])
    fun verify(
        @RequestParam("hub.mode", required = false) mode: String?,
        @RequestParam("hub.verify_token", required = false) token: String?,
        @RequestParam("hub.challenge", required = false) challenge: String?,
    ): ResponseEntity<String> =
        if (mode == "subscribe" && props.verifyToken.isNotBlank() && token != null && challenge != null &&
            java.security.MessageDigest.isEqual(token.toByteArray(), props.verifyToken.toByteArray())) {
            ResponseEntity.ok(challenge)
        } else {
            ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        }

    @PostMapping(consumes = [MediaType.ALL_VALUE])
    fun receive(
        request: HttpServletRequest,
        @RequestHeader(SignatureVerifier.HEADER, required = false) signature: String?,
    ): ResponseEntity<String> {
        // Read at most one byte past the limit, so a huge (or endless chunked) body is never held in memory.
        if (request.contentLengthLong > settings.maxBodyBytes) return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build()
        val body = request.inputStream.use { it.readNBytes(settings.maxBodyBytes + 1) }
        if (body.size > settings.maxBodyBytes) return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build()
        if (!verifier.isValid(body, signature)) {
            log.warn("Rejected webhook with invalid or missing signature")
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        }
        val json = String(body, Charsets.UTF_8)
        if (runCatching { mapper.readTree(json) }.isFailure) return ResponseEntity.badRequest().build()
        events.insert("whatsapp", json)
        return ResponseEntity.ok("EVENT_RECEIVED")
    }
}
