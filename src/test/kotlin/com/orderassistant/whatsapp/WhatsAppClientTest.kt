package com.orderassistant.whatsapp

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

class WhatsAppClientTest {
    private val graph = FakeGraphApi()
    private val sleeps = mutableListOf<Long>()
    private val client = WhatsAppClient(
        WhatsAppProperties(accessToken = "TEST_TOKEN", graphBaseUrl = graph.baseUrl, graphApiVersion = "vTEST", extraMediaHosts = listOf("127.0.0.1")),
        sleeper = { sleeps += it },
    )
    private val mapper = jacksonObjectMapper()

    @AfterEach fun close() = graph.close()

    private fun lastBody(): Map<String, Any?> = mapper.readValue(graph.requests.last().body)

    @Test
    fun `send text posts to the messages endpoint with bearer token`() {
        val id = client.sendText("PNID", "233200000001", "Hello", replyTo = "wamid.IN1")
        assertEquals("wamid.OUT1", id)
        val req = graph.requests.single()
        assertEquals("/vTEST/PNID/messages", req.path)
        assertEquals(listOf("Bearer TEST_TOKEN"), req.headers["Authorization"])
        val body = lastBody()
        assertEquals("text", body["type"])
        assertEquals("233200000001", body["to"])
        assertEquals(mapOf("body" to "Hello", "preview_url" to false), body["text"])
        assertEquals(mapOf("message_id" to "wamid.IN1"), body["context"])
    }

    @Test
    fun `send buttons builds an interactive button message`() {
        client.sendButtons("PNID", "2332", "Confirm your order?", listOf(ReplyButton("yes", "Yes"), ReplyButton("change", "Change")))
        @Suppress("UNCHECKED_CAST")
        val interactive = lastBody()["interactive"] as Map<String, Any?>
        assertEquals("button", interactive["type"])
        assertTrue(graph.requests.last().body.contains("\"reply\":{\"id\":\"change\",\"title\":\"Change\"}"))
    }

    @Test
    fun `button limits are enforced before calling the API`() {
        assertThrows<IllegalArgumentException> {
            client.sendButtons("PNID", "2332", "x", (1..4).map { ReplyButton("$it", "B$it") })
        }
        assertThrows<IllegalArgumentException> {
            client.sendButtons("PNID", "2332", "x", listOf(ReplyButton("1", "This title is far too long")))
        }
        assertTrue(graph.requests.isEmpty())
    }

    @Test
    fun `list, template, audio and mark-read shapes`() {
        client.sendList("PNID", "2332", "Which size?", "Choose", listOf(ListSection("Sizes", listOf(ListRow("s39", "39"), ListRow("s40", "40")))))
        assertTrue(graph.requests.last().body.contains("\"type\":\"list\""))
        client.sendTemplate("PNID", "2332", "order_confirmed", "en")
        assertEquals(mapOf("name" to "order_confirmed", "language" to mapOf("code" to "en")), lastBody()["template"])
        client.sendAudio("PNID", "2332", "MEDIA1")
        assertEquals(mapOf("id" to "MEDIA1"), lastBody()["audio"])
        client.markReadWithTyping("PNID", "wamid.IN9")
        assertEquals("read", lastBody()["status"])
        assertEquals(mapOf("type" to "text"), lastBody()["typing_indicator"])
    }

    @Test
    fun `retries 5xx with backoff then succeeds`() {
        graph.enqueue("/messages", FakeGraphApi.Response(500, """{"error":{"message":"oops","code":1}}"""))
        graph.enqueue("/messages", FakeGraphApi.Response(429, """{"error":{"message":"slow down","code":130429}}"""))
        assertEquals("wamid.OUT3", client.sendText("PNID", "2332", "hi"))
        assertEquals(listOf(500L, 1000L), sleeps)
    }

    @Test
    fun `client errors are typed and not retried`() {
        graph.enqueue("/messages", FakeGraphApi.Response(400, """{"error":{"message":"Invalid parameter","code":100,"fbtrace_id":"T1"}}"""))
        val e = assertThrows<WhatsAppApiException> { client.sendText("PNID", "2332", "hi") }
        assertEquals(400, e.httpStatus)
        assertEquals(100, e.errorCode)
        assertFalse(e.retryable)
        assertEquals(1, graph.requests.size)
    }

    @Test
    fun `gives up after max attempts`() {
        graph.default = { FakeGraphApi.Response(503, "{}") }
        val e = assertThrows<WhatsAppApiException> { client.sendText("PNID", "2332", "hi") }
        assertTrue(e.retryable)
        assertEquals(3, graph.requests.size)
    }

    @Test
    fun `upload and download media`() {
        graph.enqueue("/media", FakeGraphApi.Response(200, """{"id":"MEDIA9"}"""))
        assertEquals("MEDIA9", client.uploadMedia("PNID", byteArrayOf(1, 2, 3), "audio/ogg", "reply.ogg"))
        assertTrue(graph.requests.last().body.contains("name=\"messaging_product\""))

        graph.enqueue("/MEDIA_ID_001", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/abc","mime_type":"audio/ogg","sha256":"h"}"""))
        graph.enqueue("/files/abc", FakeGraphApi.Response(200, "OGGDATA", "audio/ogg"))
        val media = client.downloadMedia("MEDIA_ID_001")
        assertArrayEquals("OGGDATA".toByteArray(), media.bytes)
        assertEquals("audio/ogg", media.mimeType)
        assertEquals(listOf("Bearer TEST_TOKEN"), graph.requests.last().headers["Authorization"])
    }

    @Test
    fun `media larger than the cap is refused, from Meta's file size or while reading`() {
        graph.enqueue("/BIG1", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/big1","file_size":5000}"""))
        assertThrows<MediaTooLargeException> { client.downloadMedia("BIG1", maxBytes = 1000) }
        assertFalse(graph.requests.any { it.path.endsWith("/files/big1") }, "the file itself is never fetched")

        graph.enqueue("/BIG2", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/big2"}"""))
        graph.enqueue("/files/big2", FakeGraphApi.Response(200, "x".repeat(1001), "audio/ogg"))
        assertThrows<MediaTooLargeException> { client.downloadMedia("BIG2", maxBytes = 1000) }

        graph.enqueue("/OK", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/ok"}"""))
        graph.enqueue("/files/ok", FakeGraphApi.Response(200, "x".repeat(1000), "audio/ogg"))
        assertEquals(1000, client.downloadMedia("OK", maxBytes = 1000).bytes.size)
    }

    @Test
    fun `missing config fails clearly`() {
        val e = assertThrows<IllegalStateException> { WhatsAppClient(WhatsAppProperties(accessToken = "t")).sendText("P", "1", "x") }
        assertTrue(e.message!!.contains("graph-api-version"))
    }

    @Test
    fun `a timed-out send is not retried, because Meta may have accepted it`() {
        val slow = WhatsAppClient(
            WhatsAppProperties(accessToken = "TEST_TOKEN", graphBaseUrl = graph.baseUrl, graphApiVersion = "vTEST", requestTimeout = java.time.Duration.ofMillis(200)),
            sleeper = { sleeps += it },
        )
        graph.enqueue("/messages", FakeGraphApi.Response(200, """{"messages":[{"id":"wamid.LATE"}]}""", delayMs = 1000))
        assertThrows<WhatsAppDeliveryUnknownException> { slow.sendText("PNID", "2332", "Hello") }
        assertEquals(1, graph.requests.size)
    }

    @Test
    fun `a timed-out mark-read is retried, because repeating it is harmless`() {
        val slow = WhatsAppClient(
            WhatsAppProperties(accessToken = "TEST_TOKEN", graphBaseUrl = graph.baseUrl, graphApiVersion = "vTEST", requestTimeout = java.time.Duration.ofMillis(200)),
            sleeper = { sleeps += it },
        )
        graph.enqueue("/messages", FakeGraphApi.Response(200, """{"success":true}""", delayMs = 1000))
        slow.markReadWithTyping("PNID", "wamid.IN1")
        assertEquals(2, graph.requests.size)
    }

    @Test
    fun `a send that cannot connect is retried, because it never reached Meta`() {
        val closed = java.net.ServerSocket(0).use { it.localPort }  // nothing listens here any more
        val offline = WhatsAppClient(
            WhatsAppProperties(accessToken = "TEST_TOKEN", graphBaseUrl = "http://127.0.0.1:$closed", graphApiVersion = "vTEST"),
            sleeper = { sleeps += it },
        )
        assertThrows<java.net.ConnectException> { offline.sendText("PNID", "2332", "Hello") }
        assertEquals(2, sleeps.size, "3 attempts, 2 backoffs")
    }

    @Test
    fun `media tokens go only to Meta hosts (SEC_8)`() {
        graph.enqueue("/EVIL", FakeGraphApi.Response(200, """{"url":"https://attacker.example/steal","mime_type":"audio/ogg"}"""))
        assertThrows<WhatsAppApiException> { client.downloadMedia("EVIL") }
        assertTrue(graph.requests.none { it.path.contains("steal") })
        val strict = WhatsAppClient(WhatsAppProperties(accessToken = "T", graphBaseUrl = graph.baseUrl, graphApiVersion = "vTEST"), sleeper = {})
        graph.enqueue("/LOCAL", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/local"}"""))
        assertThrows<WhatsAppApiException> { strict.downloadMedia("LOCAL") }
        assertTrue(graph.requests.none { it.path == "/files/local" }, "a plain-http local URL is refused unless listed")
    }

    @Test
    fun `verifyNumber asks Meta with the pasted token and checks the id (SEC_8)`() {
        graph.enqueue("/vTEST/123456", FakeGraphApi.Response(200, """{"id":"123456","display_phone_number":"+233 24 000 0000"}"""))
        assertEquals("+233 24 000 0000", client.verifyNumber("123456", "PASTED").displayPhoneNumber)
        assertEquals(listOf("Bearer PASTED"), graph.requests.last().headers["Authorization"])
        graph.enqueue("/vTEST/123456", FakeGraphApi.Response(200, """{"id":"999"}"""))
        assertThrows<WhatsAppApiException> { client.verifyNumber("123456", "PASTED") }
        graph.enqueue("/vTEST/123456", FakeGraphApi.Response(401, """{"error":{"message":"Invalid OAuth access token","code":190}}"""))
        assertThrows<WhatsAppApiException> { client.verifyNumber("123456", "PASTED") }
    }
}
