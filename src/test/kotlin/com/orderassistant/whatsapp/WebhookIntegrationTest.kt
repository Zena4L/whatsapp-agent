package com.orderassistant.whatsapp

import com.embabel.common.ai.model.ModelProvider
import org.springframework.test.context.bean.override.mockito.MockitoBean
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.messaging.MessageLogRepository
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration

/** P2.7: webhook -> store -> process -> log -> echo, against real Postgres and a fake Graph API. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class WebhookIntegrationTest {

    // No Ollama in CI: Embabel refuses to start without a model, and these tests never call one.
    @MockitoBean
    lateinit var modelProvider: ModelProvider

    companion object {
        const val SECRET = "test-app-secret"
        const val VERIFY = "test-verify-token"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))

        @JvmStatic
        val graph = FakeGraphApi()

        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("app.whatsapp.app-secret") { SECRET }
            registry.add("app.whatsapp.verify-token") { VERIFY }
            registry.add("app.whatsapp.access-token") { "TEST_TOKEN" }
            registry.add("app.whatsapp.graph-base-url") { graph.baseUrl }
            registry.add("app.whatsapp.extra-media-hosts") { "127.0.0.1" }
            registry.add("app.whatsapp.graph-api-version") { "vTEST" }
            registry.add("app.whatsapp.echo-enabled") { "true" }
            registry.add("app.whatsapp.initial-backoff") { "1ms" }
            registry.add("app.whatsapp.request-timeout") { "500ms" }
            registry.add("app.dev.seed-phone-number-id") { "PHONE_NUMBER_ID" }
            // Drive processing from the test instead of the background poller.
            registry.add("app.webhooks.poll-interval") { "1h" }
        }

        @AfterAll @JvmStatic fun stopGraph() = graph.close()
    }

    @Autowired lateinit var mvc: MockMvc
    private val jdbc: JdbcClient by lazy { com.orderassistant.ownerJdbc(postgres) }
    @Autowired lateinit var processor: WebhookProcessor
    @Autowired lateinit var businesses: BusinessRepository
    @Autowired lateinit var events: WebhookEventRepository
    @Autowired lateinit var messages: MessageLogRepository

    private val signer = SignatureVerifier(SECRET)

    @BeforeEach
    fun reset() {
        jdbc.sql("TRUNCATE audio_asset, message_log, webhook_event, order_item, payment, customer_order, variant, product, customer CASCADE").update()
        businesses.ensure("Dev business (test number)", "PHONE_NUMBER_ID")
        graph.requests.clear()
        graph.default = { FakeGraphApi.Response(200, """{"messages":[{"id":"wamid.OUT${graph.requests.size}"}]}""") }
    }

    private fun fixture(name: String) = javaClass.getResource("/fixtures/webhooks/$name.json")!!.readBytes()

    private fun deliver(body: ByteArray, signature: String? = "sha256=" + signer.sign(body)) =
        mvc.perform(
            post("/webhooks/whatsapp").contentType(MediaType.APPLICATION_JSON).content(body)
                .apply { if (signature != null) header(SignatureVerifier.HEADER, signature) },
        )

    private fun drain() { while (processor.processNext()) { } }

    private fun count(sql: String): Int = jdbc.sql(sql).query(Int::class.java).single()

    private fun echoes() = graph.requests.filter { it.path.endsWith("/messages") && it.body.contains("\"type\":\"text\"") }

    @Test
    fun `verification handshake`() {
        mvc.perform(get("/webhooks/whatsapp").param("hub.mode", "subscribe").param("hub.verify_token", VERIFY).param("hub.challenge", "12345"))
            .andExpect(status().isOk).andExpect(content().string("12345"))
        mvc.perform(get("/webhooks/whatsapp").param("hub.mode", "subscribe").param("hub.verify_token", "wrong").param("hub.challenge", "1"))
            .andExpect(status().isForbidden)
    }

    @Test
    fun `bad or missing signature is rejected and nothing is stored`() {
        deliver(fixture("text"), signature = "sha256=deadbeef").andExpect(status().isUnauthorized)
        deliver(fixture("text"), signature = null).andExpect(status().isUnauthorized)
        assertEquals(0, count("SELECT count(*) FROM webhook_event"))
    }

    @Test
    fun `text is stored, logged and echoed (Gate 2 flow)`() {
        deliver(fixture("text")).andExpect(status().isOk).andExpect(content().string("EVENT_RECEIVED"))
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'PENDING'"))
        drain()

        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE'"))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE wa_user_id = '233200000001' AND display_name = 'Kofi'"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND wa_message_id = 'wamid.TEXT001' AND handled_at IS NOT NULL"))
        val echo = echoes().single()
        assertEquals("/vTEST/PHONE_NUMBER_ID/messages", echo.path)
        assertTrue(echo.body.contains("You said: pls 2 black sneakers sz 42, madina sat"))
        assertTrue(echo.body.contains("\"message_id\":\"wamid.TEXT001\""))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'OUT' AND wa_message_id = 'wamid.OUT1'"))
    }

    @Test
    fun `duplicate delivery is logged once and echoed once`() {
        deliver(fixture("text")); deliver(fixture("text"))
        drain()
        assertEquals(2, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE'"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN'"))
        assertEquals(1, echoes().size)
    }

    @Test
    fun `voice note, button reply and reply-to-post are normalised and logged`() {
        deliver(fixture("voice_note")); deliver(fixture("button_reply")); deliver(fixture("reply_to_product_post"))
        drain()
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE wa_message_id = 'wamid.VOICE001' AND modality = 'VOICE_NOTE'"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE wa_message_id = 'wamid.BUTTON001' AND modality = 'BUTTON_REPLY' AND text = 'Yes'"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE wa_message_id = 'wamid.REPLY001' AND reply_to_wa_message_id = 'wamid.PRODUCT_POST001'"))
        assertTrue(echoes().any { it.body.contains("You said: [voice_note]") })
        assertEquals(3, count("SELECT count(*) FROM customer"))
    }

    @Test
    fun `failed reply waits for its backoff, is retried once due, then not repeated`() {
        graph.enqueue("/messages", FakeGraphApi.Response(400, """{"error":{"message":"bad","code":100}}"""))
        deliver(fixture("text"))
        drain()  // first attempt fails; the retry is scheduled ~5 s later, so drain stops
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'PENDING' AND attempts = 1 AND next_attempt_at > now() AND locked_until IS NULL"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND handled_at IS NULL AND claimed_until IS NULL"))
        assertFalse(processor.processNext(), "not due yet")

        jdbc.sql("UPDATE webhook_event SET next_attempt_at = now()").update()
        drain()
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE' AND attempts = 2"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND handled_at IS NOT NULL"))
        assertEquals(2, echoes().size, "one failed call, one successful")
    }

    @Test
    fun `backoff doubles after each failure`() {
        deliver(fixture("text"))
        val id = jdbc.sql("SELECT id FROM webhook_event").query(java.util.UUID::class.java).single()
        jdbc.sql("UPDATE webhook_event SET attempts = 4").update()  // the 4th attempt, counted when it was claimed
        events.markAttemptFailed(id, "boom", maxAttempts = 8, backoff = Duration.ofSeconds(5))
        // 5 s x 2^(4 - 1) = 40 s
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE next_attempt_at BETWEEN now() + interval '39 s' AND now() + interval '41 s'"))
    }

    @Test
    fun `the last failed attempt marks the event FAILED and it is never retried`() {
        graph.default = { FakeGraphApi.Response(400, """{"error":{"message":"bad","code":100}}""") }
        deliver(fixture("text"))
        jdbc.sql("UPDATE webhook_event SET attempts = 7").update()  // max-attempts is 8
        drain()
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'FAILED' AND attempts = 8 AND last_error LIKE '%bad%'"))
        jdbc.sql("UPDATE webhook_event SET next_attempt_at = now()").update()
        assertFalse(processor.processNext())
        assertEquals(1, echoes().size)
    }

    @Test
    fun `a claimed event is not taken by a second worker until its lease ends`() {
        deliver(fixture("text"))
        assertNotNull(events.claimNext(8, Duration.ofMinutes(5)))     // worker A
        assertNull(events.claimNext(8, Duration.ofMinutes(5)))        // worker B gets nothing
        assertFalse(processor.processNext())
        assertTrue(echoes().isEmpty())

        jdbc.sql("UPDATE webhook_event SET locked_until = now() - interval '1 s'").update()  // worker A died
        drain()
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE'"))
        assertEquals(1, echoes().size)
    }

    @Test
    fun `only one worker may claim an inbound message`() {
        deliver(fixture("text"))
        drain()
        val id = jdbc.sql("SELECT id FROM message_log WHERE direction = 'IN'").query(java.util.UUID::class.java).single()
        val shop = businesses.findByPhoneNumberId("PHONE_NUMBER_ID")!!.id
        com.orderassistant.security.TenantContext.asAgent(shop) {
            assertFalse(messages.claim(id, Duration.ofMinutes(5)), "already handled")

            jdbc.sql("UPDATE message_log SET handled_at = NULL").update()
            assertTrue(messages.claim(id, Duration.ofMinutes(5)))
            assertFalse(messages.claim(id, Duration.ofMinutes(5)), "held by the first claim")
            messages.release(id)
            assertTrue(messages.claim(id, Duration.ofMinutes(5)))
        }
    }

    @Test
    fun `a duplicate delivery skips a message another worker is handling`() {
        deliver(fixture("text"))
        drain()
        jdbc.sql("UPDATE message_log SET handled_at = NULL, claimed_until = now() + interval '5 min'").update()
        deliver(fixture("text"))  // Meta retry while "another worker" holds the message
        drain()
        assertEquals(1, echoes().size)
    }

    @Test
    fun `a reply that may have been delivered is not sent again`() {
        graph.enqueue("/messages", FakeGraphApi.Response(200, """{"messages":[{"id":"wamid.LATE"}]}""", delayMs = 2000))
        deliver(fixture("text"))
        drain()
        assertEquals(1, echoes().size)
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE'"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND handled_at IS NOT NULL"))
    }

    @Test
    fun `status updates and unknown numbers are accepted and ignored`() {
        deliver(fixture("status_delivered"))
        deliver(String(fixture("text")).replace("PHONE_NUMBER_ID", "SOMEONE_ELSE").toByteArray())
        drain()
        assertEquals(2, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE'"))
        assertEquals(0, count("SELECT count(*) FROM message_log"))
        assertTrue(echoes().isEmpty())
    }

    @Test
    fun `invalid json is rejected`() {
        deliver("not json".toByteArray()).andExpect(status().isBadRequest)
    }
}
