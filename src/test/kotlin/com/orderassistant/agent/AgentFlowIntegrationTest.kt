package com.orderassistant.agent

import com.embabel.agent.test.integration.EmbabelMockitoIntegrationTest
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.shop.ShopRepository
import com.orderassistant.catalog.Catalog
import com.orderassistant.console.TestChatService
import com.orderassistant.whatsapp.FakeGraphApi
import com.orderassistant.whatsapp.SignatureVerifier
import com.orderassistant.whatsapp.WebhookProcessor
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * P3.8 / Gate 3 flow on fixtures: webhook -> Embabel agent (real platform and utility planner, mocked LLM)
 * -> WhatsApp replies (fake Graph API) and orders in Postgres. The sample shop is eval/catalog.json:
 * Air sneakers GHS 350, Maxi dress GHS 260, delivery GHS 25 to every area, 5 of each variant.
 */
@AutoConfigureMockMvc
@Testcontainers
@org.springframework.context.annotation.Import(com.orderassistant.listening.FakeListenerConfig::class, com.orderassistant.photos.FakeSpotterConfig::class)
class AgentFlowIntegrationTest : EmbabelMockitoIntegrationTest() {

    companion object {
        const val SECRET = "test-app-secret"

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
            registry.add("app.whatsapp.verify-token") { "verify" }
            registry.add("app.whatsapp.access-token") { "TEST_TOKEN" }
            registry.add("app.whatsapp.graph-base-url") { graph.baseUrl }
            registry.add("app.whatsapp.extra-media-hosts") { "127.0.0.1" }
            registry.add("app.whatsapp.graph-api-version") { "vTEST" }
            registry.add("app.whatsapp.initial-backoff") { "1ms" }
            registry.add("app.agent.enabled") { "true" }
            registry.add("app.agent.think-on-retry") { "false" }   // the fake prompt layer has no thinking support
            registry.add("app.dev.seed-phone-number-id") { "PHONE_NUMBER_ID" }
            registry.add("app.webhooks.poll-interval") { "1h" }
            // P9.5f: each plan has a shop-wide turns-an-hour limit, and the limiter outlives each test; keep it out of the way.
            listOf("TRIAL", "STARTER", "BUSINESS", "PRO").forEach { registry.add("app.billing.plans.$it.turns-per-hour") { "100000" } }
        }

        @AfterAll @JvmStatic fun stopGraph() = graph.close()
    }

    @Autowired lateinit var mvc: MockMvc
    private val jdbc: JdbcClient by lazy { com.orderassistant.ownerJdbc(postgres) }
    @Autowired lateinit var processor: WebhookProcessor
    @Autowired lateinit var businesses: BusinessRepository
    @Autowired lateinit var shops: ShopRepository
    @Autowired lateinit var testChat: TestChatService
    @Autowired lateinit var listener: com.orderassistant.listening.FakeListener
    @Autowired lateinit var spotter: com.orderassistant.photos.FakeSpotter

    private val signer = SignatureVerifier(SECRET)
    private val seq = AtomicInteger()

    @BeforeEach
    fun reset() {
        spotter.calls.clear()
        jdbc.sql(
            "UPDATE business SET agent_enabled = TRUE, test_order_confirmed_at = NULL, delivery_coverage = 'NATIONWIDE', station_fee_minor = 0, " +
                "rules = '{}', opening_hours = '[]', service_capacity = 1, voice = '{}', messages = '{}', next_plan = NULL",
        ).update()
        jdbc.sql(
            "TRUNCATE conversation_turn, order_event, customer_note, handoff, conversation_state, audio_asset, message_log, webhook_event, order_item, payment, customer_order, variant, product, delivery_zone, customer CASCADE",
        ).update()
        val business = businesses.ensure("Ama's Closet", "PHONE_NUMBER_ID")
        jdbc.sql("UPDATE business SET name = 'Ama''s Closet' WHERE id = :b").param("b", business.id).update()
        setPlan("TRIAL")
        com.orderassistant.security.TenantContext.asSystem(business.id) {
            shops.seedIfEmpty(business.id, Catalog.load(Path.of("eval/catalog.json")), 5, 2500, "Sample shop", "Pay by mobile money")
        }
        graph.requests.clear()
        graph.default = { FakeGraphApi.Response(200, """{"messages":[{"id":"wamid.OUT${seq.incrementAndGet()}"}]}""") }
        clearInvocations(llmOperations)
        listener.answer = "hello"; listener.calls.clear()
    }

    // --- helpers -------------------------------------------------------------------------------------------

    private fun send(messageJson: String) {
        val body = """
            {"object":"whatsapp_business_account","entry":[{"id":"WABA","changes":[{"field":"messages","value":{
              "messaging_product":"whatsapp",
              "metadata":{"display_phone_number":"15550001111","phone_number_id":"PHONE_NUMBER_ID"},
              "contacts":[{"profile":{"name":"Kofi"},"wa_id":"233200000001"}],
              "messages":[$messageJson]}}]}]}
        """.trimIndent().toByteArray()
        mvc.perform(
            post("/webhooks/whatsapp").contentType(MediaType.APPLICATION_JSON).content(body)
                .header(SignatureVerifier.HEADER, "sha256=" + signer.sign(body)),
        ).andExpect(status().isOk)
        while (processor.processNext()) { }
    }

    private fun header(type: String) =
        """"from":"233200000001","id":"wamid.IN${seq.incrementAndGet()}","timestamp":"${1798675200 + seq.get()}","type":"$type""""

    private fun text(body: String) = send("""{${header("text")},"text":{"body":${q(body)}}}""")
    private fun textReplyingTo(body: String, context: String) =
        send("""{${header("text")},"context":$context,"text":{"body":${q(body)}}}""")
    private fun tapButton(id: String) = send("""{${header("interactive")},"interactive":{"type":"button_reply","button_reply":{"id":${q(id)},"title":"x"}}}""")
    private fun pickRow(id: String, title: String) =
        send("""{${header("interactive")},"interactive":{"type":"list_reply","list_reply":{"id":${q(id)},"title":${q(title)}}}}""")

    /** A WhatsApp voice note: the Graph API serves the media URL, then the bytes. */
    private fun voiceNote(mediaId: String = "MEDIA${seq.get() + 1}") {
        graph.enqueue("/$mediaId", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/$mediaId","mime_type":"audio/ogg; codecs=opus","sha256":"x"}"""))
        graph.enqueue("/files/$mediaId", FakeGraphApi.Response(200, "OggS-fake-voice-bytes", "audio/ogg"))
        send("""{${header("audio")},"audio":{"id":"$mediaId","mime_type":"audio/ogg; codecs=opus","voice":true}}""")
    }

    /** Phase C.7: a WhatsApp photo, optionally with a caption: the Graph API serves the media URL, then the image. */
    private fun photo(caption: String? = null, mediaId: String = "IMG${seq.get() + 1}") {
        graph.enqueue("/$mediaId", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/$mediaId","mime_type":"image/png","sha256":"x"}"""))
        graph.enqueue("/files/$mediaId", FakeGraphApi.Response(200, "", "image/png", bytes = com.orderassistant.photos.FakeSpotter.png()))
        val cap = caption?.let { ""","caption":${q(it)}""" } ?: ""
        send("""{${header("image")},"image":{"id":"$mediaId","mime_type":"image/png"$cap}}""")
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun replies() = graph.requests.filter { it.path.endsWith("/messages") }
    private fun lastReply() = replies().last().body
    private fun count(sql: String): Int = jdbc.sql(sql).query(Int::class.java).single()

    private fun extractorReturns(intent: CustomerIntent) =
        whenCreateObject({ it.contains("extract what the customer wants") }, CustomerIntent::class.java).thenReturn(intent)

    private fun orderButtonId(kind: String): String =
        Regex("\"id\":\"($kind:[0-9a-f-]{36})\"").find(lastReply())!!.groupValues[1]

    // --- tests ---------------------------------------------------------------------------------------------

    @Test
    fun `a customer sending too fast gets one busy reply and no LLM call (SEC_8)`() {
        // Six taps on a button for an order that doesn't exist: answered in code, each one a turn.
        repeat(6) { tapButton("confirm:${java.util.UUID.randomUUID()}") }
        val before = replies().size
        clearInvocations(llmOperations)

        text("hello? are you there? what is the price of the maxi dress")
        verifyNoInteractions(llmOperations)
        assertEquals(before + 1, replies().size)
        assertTrue(lastReply().contains("Give me a moment"), lastReply())

        text("hello??")
        verifyNoInteractions(llmOperations)
        assertEquals(before + 1, replies().size, "the busy reply goes out at most once a minute")
        assertEquals(8, count("SELECT count(*) FROM message_log WHERE direction = 'IN'"), "every message is still logged for the seller")
    }

    @Test
    fun `typed order goes request - confirmation buttons - confirmed order in the DB (Gate 3 flow)`() {
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "forty two", 2)), "madina", "Saturday", emptyList(), 0.9),
        )
        text("pls 2 black sneakers size forty two, deliver to madina on saturday")

        // Proposal: prices from the DB (2 x 350 + 25 delivery), with Yes/Change buttons.
        val proposal = lastReply()
        assertTrue(proposal.contains("\"type\":\"button\""), proposal)
        assertTrue(proposal.contains("2 × Air sneakers (black, size 42) — GHS 700"), proposal)
        assertTrue(proposal.contains("Deliver to: Madina (Saturday)"), proposal)
        assertTrue(proposal.contains("Delivery: GHS 25"), proposal)
        assertTrue(proposal.contains("Total: GHS 725"), proposal)
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'PENDING_CONFIRMATION' AND total_minor = 72500"))
        assertEquals(0, count("SELECT coalesce(sum(reserved), 0) FROM variant"), "nothing reserved before confirmation")

        tapButton(orderButtonId("confirm"))

        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'CONFIRMED' AND total_minor = 72500"))
        assertEquals(2, count("SELECT reserved FROM variant v JOIN product p ON p.id = v.product_id WHERE p.code = 'SNK-AIR' AND v.option_values = '{black,42}'"))
        assertTrue(lastReply().contains("Your order is confirmed"), lastReply())
        assertEquals(2, replies().size, "one reply per message")

        // Tapping confirm again (or a webhook retry) reserves nothing more.
        tapButton(orderButtonIdFromDb())
        assertEquals(2, count("SELECT sum(reserved) FROM variant"))
        assertTrue(lastReply().contains("already confirmed"))

        // Phase I.1: each turn is recorded for insights, and the order keeps its history.
        assertEquals(1, count("SELECT count(*) FROM conversation_turn WHERE intent = 'PLACE_ORDER' AND route = 'PROPOSE_ORDER' AND order_id IS NOT NULL AND products @> '[{\"code\":\"SNK-AIR\",\"options\":[\"black\"],\"qty\":2}]'"))
        assertEquals(2, count("SELECT count(*) FROM conversation_turn WHERE route = 'CONFIRM_ORDER' AND intent IS NULL"))
        assertEquals(1, count("SELECT count(*) FROM order_event WHERE from_status IS NULL AND to_status = 'PENDING_CONFIRMATION' AND actor = 'AGENT'"))
        assertEquals(1, count("SELECT count(*) FROM order_event WHERE from_status = 'PENDING_CONFIRMATION' AND to_status = 'CONFIRMED' AND actor = 'CUSTOMER'"))
        assertEquals(0, count("SELECT count(*) FROM message_log WHERE direction = 'OUT' AND sent_by IS DISTINCT FROM 'AGENT'"))
    }

    @Test
    fun `a chat the seller took over gets no bot reply, but the message is kept (Phase I_4)`() {
        text("hello")
        val before = replies().size
        jdbc.sql("UPDATE customer SET bot_paused_until = now() + interval '1 hour'").update()
        text("can I get a discount?")
        assertEquals(before, replies().size, "the bot stays quiet")
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND text = 'can I get a discount?' AND handled_at IS NOT NULL"))

        jdbc.sql("UPDATE customer SET bot_paused_until = now() - interval '1 minute'").update()
        text("hello again")
        assertEquals(before + 1, replies().size, "the bot is back once the takeover ends")
    }

    private fun orderButtonIdFromDb() = "confirm:" + jdbc.sql("SELECT id FROM customer_order").query(UUID::class.java).single()

    @Test
    fun `clarification asks exactly one question at a time, and list taps and short answers need no LLM`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", emptyList(), null, 1)), null, null, listOf("colour", "size"), 0.9))
        text("I want the maxi dress")

        // Asks the colour only: one list of the dress colours.
        assertEquals(1, replies().size)
        var reply = lastReply()
        assertTrue(reply.contains("\"type\":\"list\""), reply)
        assertTrue(reply.contains("Which colour of the Maxi dress?"), reply)
        assertFalse(reply.contains("size", ignoreCase = true) && reply.contains("Which size"), reply)
        assertTrue(reply.contains("pick:OPTION:0:Colour:red"), reply)

        clearInvocations(llmOperations)
        pickRow("pick:OPTION:0:Colour:red", "red")
        reply = lastReply()
        assertTrue(reply.contains("Which size of the Maxi dress?"), reply)

        text("medium")   // typed answer to the size question, read without the LLM
        reply = lastReply()
        assertTrue(reply.contains("What's your delivery address?"), reply)
        assertTrue(reply.contains("Madina (GHS 25)"), reply)

        text("East Legon")
        reply = lastReply()
        assertTrue(reply.contains("1 × Maxi dress (red, size M) — GHS 260"), reply)
        assertTrue(reply.contains("Total: GHS 285"), reply)
        verifyNoInteractions(llmOperations)
        assertEquals(4, replies().size, "colour, size, place, proposal")
    }

    // --- Phase D: nationwide delivery ---------------------------------------------------------------------

    private fun sneakersTo(place: String?) = extractorReturns(
        CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), place, null, emptyList(), 0.9),
    )

    private fun businessId(): UUID = jdbc.sql("SELECT id FROM business WHERE whatsapp_phone_number_id = 'PHONE_NUMBER_ID'").query(UUID::class.java).single()

    @Test
    fun `nationwide - an address outside the shop's areas goes by bus, with the station fee on the order (P D_8)`() {
        jdbc.sql("UPDATE business SET station_fee_minor = 2000").update()
        sneakersTo("Market Circle, near the Melcom, Takoradi")
        text("2 black sneakers size 42, send to Market Circle, near the Melcom, Takoradi")

        val proposal = lastReply()
        assertTrue(proposal.contains("Deliver to: Market Circle, near the Melcom, Takoradi"), proposal)
        assertTrue(proposal.contains("Sent by bus: GHS 20 to take it to the bus station"), proposal)
        assertTrue(proposal.contains("Total: GHS 720"), proposal)
        assertTrue(proposal.contains("You pay the bus or driver when it arrives"), proposal)
        assertEquals(1, count(
            "SELECT count(*) FROM customer_order WHERE delivery_by_bus AND delivery_fee_minor = 2000 AND total_minor = 72000 " +
                "AND delivery_region = 'Western' AND delivery_location = 'Market Circle, near the Melcom, Takoradi'",
        ))
        tapButton(orderButtonId("confirm"))
        assertTrue(lastReply().contains("(plus the bus fare, paid on arrival)"), lastReply())
    }

    @Test
    fun `nationwide - an address in one of the shop's areas uses that area's fee`() {
        sneakersTo("House 7, Madina zongo junction")
        text("2 black sneakers 42 to House 7, Madina zongo junction")
        val proposal = lastReply()
        assertTrue(proposal.contains("Delivery: GHS 25"), proposal)
        assertFalse(proposal.contains("bus"), proposal)
    }

    @Test
    fun `the agent asks for the delivery address, and a location pin answers it without the LLM`() {
        sneakersTo(null)
        text("2 black sneakers size 42")
        val ask = lastReply()
        assertTrue(ask.contains("What's your delivery address?"), ask)
        assertTrue(ask.contains("send your location"), ask)

        clearInvocations(llmOperations)
        send("""{${header("location")},"location":{"latitude":6.6885,"longitude":-1.6244,"name":"Adum","address":"Kumasi"}}""")
        val proposal = lastReply()
        assertTrue(proposal.contains("Deliver to: Adum, Kumasi (near "), proposal)
        assertTrue(proposal.contains("Sent by bus: we take it to the bus station for free"), proposal)
        verifyNoInteractions(llmOperations)
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE delivery_region = 'Ashanti' AND abs(delivery_lat - 6.6885) < 0.0001 AND abs(delivery_lng + 1.6244) < 0.0001"))
    }

    @Test
    fun `specific locations - an address elsewhere is told where the shop delivers, and the seller takes over on the third try`() {
        jdbc.sql("UPDATE business SET delivery_coverage = 'SPECIFIC_LOCATIONS'").update()
        sneakersTo("Takoradi")
        text("2 black sneakers 42 to Takoradi")
        var reply = lastReply()
        assertTrue(reply.contains("only delivers to"), reply)
        assertTrue(reply.contains("Madina (GHS 25)"), reply)
        assertTrue(reply.contains("can't deliver to Takoradi, Western"), reply)
        assertEquals(0, count("SELECT count(*) FROM customer_order"))

        text("Kumasi then")   // a short answer naming a known town: read without the LLM
        reply = lastReply()
        assertTrue(reply.contains("can't deliver to Kumasi, Ashanti"), reply)
        assertEquals(0, count("SELECT count(*) FROM handoff"))

        text("Tamale")        // the same question twice is enough: the seller takes over
        reply = lastReply()
        assertTrue(reply.contains("I've passed your message"), reply)
        assertEquals(1, count("SELECT count(*) FROM handoff"))
    }

    @Test
    fun `typing yes after a proposal confirms it`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("BAG-TOTE", "bag", listOf("brown"), null, 1)), "Osu", null, emptyList(), 0.9))
        text("1 brown tote bag to Osu")
        assertTrue(lastReply().contains("Shall I confirm it?"))
        text("Yes")
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'CONFIRMED'"))
    }

    @Test
    fun `sold-out choice offers what is in stock`() {
        jdbc.sql("UPDATE variant SET stock = 0 WHERE option_values = '{black,42}'").update()
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 1)), "Madina", null, emptyList(), 0.9))
        text("black sneakers 42 to madina")
        val reply = lastReply()
        assertTrue(reply.contains("sold out"), reply)
        assertTrue(reply.contains("pick:OPTION:0:Size:43"), reply)
        assertFalse(reply.contains("pick:OPTION:0:Size:42"), reply)
        assertEquals(0, count("SELECT count(*) FROM customer_order"))
        assertEquals(1, count("SELECT count(*) FROM conversation_turn WHERE route = 'CLARIFY' AND missing_kind = 'STOCK' AND missing_detail = 'SNK-AIR|black|42'"))
    }

    @Test
    fun `prices never come from the LLM - an answer with an invented price is replaced by database facts`() {
        extractorReturns(CustomerIntent(IntentType.ASK_QUESTION, listOf(RequestedItem("SNK-AIR", "sneakers")), null, null, emptyList(), 0.9))
        whenGenerateText({ it.contains("Answer the customer's") }).thenReturn("The sneakers are GHS 299 today only!")
        text("how much are the sneakers?")
        val reply = lastReply()
        assertFalse(reply.contains("299"), reply)
        assertTrue(reply.contains("Air sneakers: GHS 350"), reply)
    }

    @Test
    fun `an answer that uses only database amounts is sent as written`() {
        extractorReturns(CustomerIntent(IntentType.ASK_QUESTION, listOf(RequestedItem("SNK-AIR", "sneakers")), null, null, emptyList(), 0.9))
        whenGenerateText({ it.contains("Answer the customer's") && it.contains("Air sneakers: GHS 350") })
            .thenReturn("Yes, the Air sneakers are GHS 350 and come in black, white and red.")
        text("do you have sneakers?")
        assertTrue(lastReply().contains("Yes, the Air sneakers are GHS 350"))
    }

    @Test
    fun `off-topic requests are redirected to the shop without calling the LLM`() {
        text("write me a poem about the sea")
        assertTrue(lastReply().contains("I can only help with Ama's Closet"), lastReply())
        verifyNoInteractions(llmOperations)
    }

    @Test
    fun `asking for a person hands off to the seller`() {
        text("I want to talk to the seller please")
        assertTrue(lastReply().contains("I've passed your message to Ama's Closet"))
        assertEquals(1, count("SELECT count(*) FROM handoff WHERE resolved_at IS NULL"))
        verifyNoInteractions(llmOperations)
    }

    @Test
    fun `order status comes from the database`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("BAG-TOTE", "bag", listOf("cream"), null, 1)), "Tema", null, emptyList(), 0.9))
        text("cream tote to tema")
        tapButton(orderButtonId("confirm"))
        extractorReturns(CustomerIntent(IntentType.ORDER_STATUS))
        text("where is my order?")
        assertTrue(lastReply().contains("confirmed, waiting for payment"), lastReply())
    }

    @Test
    fun `change button lets the customer edit the proposal, which replaces the old one`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("TSH-PLN", "tee", listOf("white"), "M", 2)), "Osu", null, emptyList(), 0.9))
        text("2 white tees M to Osu")
        tapButton(orderButtonId("change"))
        assertTrue(lastReply().contains("What would you like to change?"))

        extractorReturns(CustomerIntent(IntentType.CHANGE_ORDER, listOf(RequestedItem("TSH-PLN", "tee", listOf("black"), "M", 2)), null, null, emptyList(), 0.9))
        text("make them black")
        assertTrue(lastReply().contains("2 × Plain t-shirt (black, size M)"), lastReply())
        assertTrue(lastReply().contains("Deliver to: Osu"), lastReply())
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'PENDING_CONFIRMATION'"))
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'CANCELLED'"))
    }

    @Test
    fun `a message the model can't read gets one clarifying question`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, emptyList(), null, null, listOf("everything"), 0.1))
        text("asdfgh kjl")
        assertTrue(lastReply().contains("Sorry, I didn't quite get that"), lastReply())
        assertEquals(1, replies().size)
    }

    @Test
    fun `this one - a reply to our message about a product orders that product (P3_5)`() {
        extractorReturns(CustomerIntent(IntentType.ASK_QUESTION, listOf(RequestedItem("SND-LEA", "sandals")), null, null, emptyList(), 0.9))
        whenGenerateText({ it.contains("Answer the customer's") }).thenReturn("Yes, the Leather sandals are GHS 180.")
        text("do you have sandals?")
        val answerWamid = jdbc.sql("SELECT wa_message_id FROM message_log WHERE direction = 'OUT' AND product_id IS NOT NULL")
            .query(String::class.java).single()

        // The model can't tell what "this one" is; the reply context can.
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem(null, "this one", listOf("brown"), "40", 1)), "Kasoa", null, emptyList(), 0.8))
        textReplyingTo("I want this one, brown 40, to Kasoa", """{"from":"15550001111","id":"$answerWamid"}""")
        assertTrue(lastReply().contains("1 × Leather sandals (brown, size 40) — GHS 180"), lastReply())
        verifyCreateObject({ it.contains("replying about product SND-LEA") && it.contains("I want this one") }, CustomerIntent::class.java)
    }

    @Test
    fun `this one - a message sent from a catalog product orders that product (P3_5)`() {
        jdbc.sql("UPDATE product SET wa_retailer_id = 'RID-TOTE' WHERE code = 'BAG-TOTE'").update()
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem(null, "this", listOf("black"), null, 1)), "Osu", null, emptyList(), 0.8))
        textReplyingTo(
            "I want this in black, Osu",
            """{"from":"15550001111","id":"wamid.CATALOG1","referred_product":{"catalog_id":"CAT","product_retailer_id":"RID-TOTE"}}""",
        )
        assertTrue(lastReply().contains("1 × Tote bag (black) — GHS"), lastReply())
    }

    @Test
    fun `a shop that has not gone live gets no agent reply`() {
        jdbc.sql("UPDATE business SET agent_enabled = FALSE").update()
        text("pls 2 black sneakers size 42 to madina")
        assertEquals(0, replies().size)
        verifyNoInteractions(llmOperations)
        assertEquals(0, count("SELECT count(*) FROM customer_order"))
    }

    @Test
    fun `console test chat runs the real agent, sends nothing to WhatsApp, and gives a confirmed test order back`() {
        val business = businesses.findByPhoneNumberId("PHONE_NUMBER_ID")!!
        val seller = UUID.randomUUID()
        com.orderassistant.asSeller(com.orderassistant.console.SellerPrincipal(seller, business.id, "s@shop.test", "Seller", null)) {
            testChatFlow(business, seller)
        }
    }

    private fun testChatFlow(business: com.orderassistant.domain.Business, seller: UUID) {
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), "madina", null, emptyList(), 0.9),
        )
        val first = testChat.send(business, seller, "2 black sneakers size 42 to madina")
        val proposal = first.replies.single()
        assertTrue(proposal.text.contains("Total: GHS 725"), proposal.text)
        val confirm = proposal.buttons.first { it.id.startsWith("confirm:") }
        assertFalse(first.testOrderConfirmed)

        val second = testChat.send(business, seller, confirm.title, confirm.id)
        assertTrue(second.replies.single().text.contains("Your order is confirmed"), second.replies.toString())
        assertTrue(second.testOrderConfirmed)

        assertEquals(0, replies().size, "nothing sent to WhatsApp")
        assertEquals(0, count("SELECT coalesce(sum(reserved), 0) FROM variant"), "stock given back")
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'CANCELLED'"))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE is_test"))
        assertEquals(1, count("SELECT count(*) FROM business WHERE test_order_confirmed_at IS NOT NULL"))
        assertEquals(4, testChat.history(business.id, seller).size, "both messages and both replies are in the chat history")
        assertEquals(0, count("SELECT count(*) FROM usage_event"), "test chat never counts as AI replies (P9.5a)")

        // Start over: a fresh conversation, the old one set aside.
        testChat.reset(business.id, seller)
        assertEquals(0, testChat.history(business.id, seller).size)
    }

    @Test
    fun `a WhatsApp voice note is downloaded, listened to with the shop's words, and ordered like typed text (P4_1)`() {
        listener.answer = "Please two black sneakers size forty two to Madina"
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "forty two", 2)), "madina", null, emptyList(), 0.9),
        )
        voiceNote("MEDIA77")

        assertTrue(lastReply().contains("Total: GHS 725"), lastReply())
        assertTrue(graph.requests.any { it.path.endsWith("/MEDIA77") && it.headers["Authorization"]?.single() == "Bearer TEST_TOKEN" })
        val (size, hint) = listener.calls.single()
        assertEquals("OggS-fake-voice-bytes".length, size)
        assertTrue(hint!!.contains("Air sneakers") && hint.contains("black"), hint)
        assertEquals(1, count("SELECT count(*) FROM audio_asset WHERE media_id = 'MEDIA77' AND transcript = 'Please two black sneakers size forty two to Madina' AND size_bytes = 21 AND length(sha256) = 64"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND modality = 'VOICE_NOTE' AND text LIKE 'Please two black%'"))
        assertEquals(1, count("SELECT count(*) FROM conversation_turn WHERE modality = 'VOICE_NOTE' AND route = 'PROPOSE_ORDER'"))
    }

    @Test
    fun `a voice note with no speech in it asks the customer to send it again or type (P4_1)`() {
        listener.answer = "  \"[no speech]\"  "
        voiceNote()
        assertTrue(lastReply().contains("couldn't make out that voice note"), lastReply())
        assertEquals(1, replies().size)
        verifyNoInteractions(llmOperations)
        assertEquals(1, count("SELECT count(*) FROM audio_asset WHERE transcript IS NULL"))

        listener.answer = "  \"\"  "  // an empty answer means the same
        voiceNote()
        assertTrue(lastReply().contains("couldn't make out that voice note"), lastReply())
    }

    @Test
    fun `when the listener is down the voice note is retried later, not answered with 'couldn't make out' (P4_1)`() {
        listener.answer = null   // the listener is down
        voiceNote("MEDIA88")
        assertEquals(0, replies().size, "nothing said to the customer yet")
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'PENDING' AND attempts = 1 AND last_error LIKE '%Voice%'"))
        assertEquals(0, count("SELECT count(*) FROM audio_asset"))

        // The listener is back; the retry downloads and listens again, then answers as usual.
        listener.answer = "two black sneakers size forty two to Madina"
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "forty two", 2)), "madina", null, emptyList(), 0.9),
        )
        graph.enqueue("/MEDIA88", FakeGraphApi.Response(200, """{"url":"${graph.baseUrl}/files/MEDIA88","mime_type":"audio/ogg"}"""))
        graph.enqueue("/files/MEDIA88", FakeGraphApi.Response(200, "OggS-fake-voice-bytes", "audio/ogg"))
        jdbc.sql("UPDATE webhook_event SET next_attempt_at = now()").update()
        while (processor.processNext()) { }

        assertEquals(1, replies().size)
        assertTrue(lastReply().contains("Total: GHS 725"), lastReply())
        assertEquals(1, count("SELECT count(*) FROM audio_asset WHERE transcript LIKE 'two black%'"))
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE status = 'DONE' AND attempts = 2"))
        // P9.5a: the failed try recorded nothing; the retry that answered recorded one reply and one listen.
        assertEquals(1, count("SELECT count(*) FROM usage_event WHERE kind = 'REPLY'"))
        assertEquals(1, count("SELECT count(*) FROM usage_event WHERE kind = 'VOICE'"))
    }

    // --- P9.5a: plans and metering ---------------------------------------------------------------------------

    @Autowired lateinit var billingRepo: com.orderassistant.billing.BillingRepository

    @Autowired lateinit var billingService: com.orderassistant.billing.BillingService

    /** P9.5f: the shop's only period is [plan], started a minute ago (or ended an hour ago when [ended]). */
    private fun setPlan(plan: String, ended: Boolean = false) {
        jdbc.sql("DELETE FROM subscription_period").update()
        val (start, end) = if (ended) "now() - INTERVAL '15 days'" to "now() - INTERVAL '1 hour'" else "now() - INTERVAL '1 minute'" to "now() + INTERVAL '14 days'"
        val replies = mapOf("TRIAL" to 100, "STARTER" to 600, "BUSINESS" to 2000, "PRO" to 6000).getValue(plan)
        jdbc.sql("INSERT INTO subscription_period (id, business_id, plan, starts_at, ends_at, replies) SELECT gen_random_uuid(), id, :p, $start, $end, :r FROM business")
            .param("p", plan).param("r", replies).update()
    }

    /** [n] REPLY usage events from earlier this period (no message needed). */
    private fun usedReplies(n: Int) =
        jdbc.sql("INSERT INTO usage_event (id, business_id, kind, created_at) SELECT gen_random_uuid(), :b, 'REPLY', now() FROM generate_series(1, :n)")
            .param("b", businessId()).param("n", n).update()

    @Test
    fun `a real customer's answered message writes one REPLY usage event, and a retry adds none (P9_5a)`() {
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), "madina", null, emptyList(), 0.9),
        )
        text("pls 2 black sneakers size 42 to madina")
        assertTrue(lastReply().contains("Total: GHS 725"), lastReply())
        assertEquals(1, count("SELECT count(*) FROM usage_event WHERE kind = 'REPLY' AND message_log_id IS NOT NULL"))
        assertEquals(1, count("SELECT count(*) FROM usage_event"))

        // The same turn recorded again (a retried delivery after the replies went out) is not billed twice.
        val b = businessId()
        val messageId = jdbc.sql("SELECT message_log_id FROM usage_event").query(UUID::class.java).single()
        val added = com.orderassistant.security.TenantContext.asAgent(b) {
            billingRepo.record(b, messageId, listOf(com.orderassistant.billing.UsageKind.REPLY), java.time.Instant.now())
        }
        assertEquals(0, added)
        assertEquals(1, count("SELECT count(*) FROM usage_event"))
        assertEquals(1L, com.orderassistant.security.TenantContext.asAgent(b) { billingService.state(b).usedReplies })
    }

    @Test
    fun `over the allowance the customer hears the seller will reply, a handoff opens, and no LLM is called (P9_5a)`() {
        usedReplies(105)   // trial: 100 replies plus the 5% grace
        text("hello, what is the price of the maxi dress?")
        verifyNoInteractions(llmOperations)
        assertEquals(1, replies().size)
        assertTrue(lastReply().contains("Ama's Closet will reply to you shortly"), lastReply())
        assertEquals(1, count("SELECT count(*) FROM handoff WHERE resolved_at IS NULL AND reason = 'AI reply limit reached'"))
        assertEquals(105, count("SELECT count(*) FROM usage_event"), "the stopped reply is not an AI reply")

        // While the handoff is open, later messages wait quietly for the seller.
        text("hello??")
        verifyNoInteractions(llmOperations)
        assertEquals(1, replies().size)
        assertEquals(1, count("SELECT count(*) FROM handoff"))
        assertEquals(2, count("SELECT count(*) FROM message_log WHERE direction = 'IN'"), "every message is still logged for the seller")
    }

    @Test
    fun `within the grace margin the assistant still answers (P9_5a)`() {
        usedReplies(104)
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), "madina", null, emptyList(), 0.9),
        )
        text("pls 2 black sneakers size 42 to madina")
        assertTrue(lastReply().contains("Total: GHS 725"), lastReply())
        assertEquals(0, count("SELECT count(*) FROM handoff"))
    }

    @Test
    fun `after the trial ends the customer hears the seller will reply, with no LLM call (P9_5a)`() {
        setPlan("TRIAL", ended = true)
        text("hello")
        verifyNoInteractions(llmOperations)
        assertTrue(lastReply().contains("will reply to you shortly"), lastReply())
        assertEquals(1, count("SELECT count(*) FROM handoff WHERE reason = 'Free trial ended'"))
    }

    @Test
    fun `on Starter a voice note gets the voice-off reply and is never downloaded or listened to (P9_5a)`() {
        setPlan("STARTER")
        voiceNote("MEDIA55")
        assertTrue(lastReply().contains("can't listen to voice notes"), lastReply())
        assertTrue(listener.calls.isEmpty())
        assertFalse(graph.requests.any { it.path.endsWith("/MEDIA55") }, "the note isn't even downloaded")
        verifyNoInteractions(llmOperations)
        assertEquals(0, count("SELECT count(*) FROM usage_event"))
    }

    @Test
    fun `on Business with the seller's voice switch off a voice note is not listened to (P9_5a)`() {
        setPlan("BUSINESS")
        jdbc.sql("UPDATE business SET rules = '{\"voiceNotes\": false}'").update()
        voiceNote()
        assertTrue(lastReply().contains("can't listen to voice notes"), lastReply())
        assertTrue(listener.calls.isEmpty())

        // Switched back on: listened to as usual.
        jdbc.sql("UPDATE business SET rules = '{}'").update()
        listener.answer = "2 black sneakers size 42 to madina"
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), "madina", null, emptyList(), 0.9),
        )
        voiceNote()
        assertEquals(1, listener.calls.size)
        assertTrue(lastReply().contains("Total: GHS 725"), lastReply())
    }

    @Test
    fun `a reworded voice-off message is used (P9_5a)`() {
        setPlan("STARTER")
        jdbc.sql("UPDATE business SET messages = '{\"VOICE_OFF\": \"Please type, we can''t play voice notes.\"}'").update()
        voiceNote()
        assertTrue(lastReply().contains("Please type, we can't play voice notes."), lastReply())
    }

    @Test
    fun `test chat voice note - the browser recording is listened to and answered, and shows in the history (P4_1)`() {
        val business = businesses.findByPhoneNumberId("PHONE_NUMBER_ID")!!
        val seller = com.orderassistant.console.SellerPrincipal(UUID.randomUUID(), business.id, "s@shop.test", "Seller", null)
        listener.answer = "2 black sneakers size 42 to madina"
        extractorReturns(
            CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)), "madina", null, emptyList(), 0.9),
        )
        val audio = org.springframework.mock.web.MockMultipartFile("audio", "voice-note.webm", "audio/webm;codecs=opus", "webm-bytes".toByteArray())
        val html = mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/console/test/voice").file(audio)
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(seller))
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
                .header("HX-Request", "true"),
        ).andExpect(status().isOk).andReturn().response.contentAsString

        assertTrue(html.contains("Voice note") && html.contains("“2 black sneakers size 42 to madina”") && html.contains("Heard in 1.2 s"), html)
        assertTrue(html.contains("Total: GHS 725"), html)
        assertEquals(0, replies().size, "nothing sent to WhatsApp")
        assertEquals(1, count("SELECT count(*) FROM audio_asset WHERE mime_type = 'audio/webm;codecs=opus' AND transcript IS NOT NULL"))
        val history = com.orderassistant.asSeller(seller) { testChat.history(business.id, seller.userId) }
        assertTrue(history.first().voice && history.first().fromCustomer && history.first().text.startsWith("2 black"), history.toString())
    }

    @Test
    fun `made to order - no stock needed, the custom detail is kept word for word, and the daily limit holds (Phase C_2)`() {
        jdbc.sql("UPDATE product SET selling_mode = 'MADE_TO_ORDER', lead_days = 2, daily_cap = 3, detail_names = '{Message on the card}' WHERE code = 'DRS-MAXI'").update()
        jdbc.sql("UPDATE variant SET stock = 0 WHERE product_id = (SELECT id FROM product WHERE code = 'DRS-MAXI')").update()
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", listOf("red"), "L", 2)), "Madina", null, emptyList(), 0.9))
        text("2 red maxi dresses size L to madina")
        assertTrue(lastReply().contains("For the Maxi dress, please send the message on the card."), lastReply())

        // The answer is taken as it is: no LLM, even for words that look like chat.
        clearInvocations(llmOperations)
        val message = "Happy birthday, Ama! 🎂 Love, Kofi"
        text(message)
        verifyNoInteractions(llmOperations)
        val proposal = lastReply()
        assertTrue(proposal.contains("2 × Maxi dress (red, size L) — GHS 520"), proposal)
        assertTrue(proposal.contains("Message on the card: \\\"Happy birthday, Ama!"), proposal)
        assertTrue(proposal.contains("Made to order: ready in 2 days"), proposal)

        tapButton(orderButtonId("confirm"))
        assertTrue(lastReply().contains("Your order is confirmed"), lastReply())
        assertEquals(0, count("SELECT coalesce(sum(reserved), 0) FROM variant"), "nothing is reserved for made-to-order items")
        assertEquals("[{\"name\": \"Message on the card\", \"value\": \"$message\"}]",
            jdbc.sql("SELECT details::text FROM order_item").query(String::class.java).single())

        // 2 of 3 taken today: a second order for 2 is told only 1 is left.
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", listOf("blue"), "M", 2)), "Madina", null, emptyList(), 0.9))
        text("2 blue maxi dresses size M to madina")
        assertTrue(lastReply().contains("We can only take 1 more Maxi dress today."), lastReply())
    }

    @Test
    fun `pre-order - the proposal and confirmation ask for the deposit, worked out in code (Phase C_2)`() {
        jdbc.sql("UPDATE product SET selling_mode = 'PRE_ORDER', arrives_in_days = 14, deposit_percent = 50 WHERE code = 'SNK-AIR'").update()
        jdbc.sql("UPDATE variant SET stock = 0 WHERE product_id = (SELECT id FROM product WHERE code = 'SNK-AIR')").update()
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 1)), "Madina", null, emptyList(), 0.9))
        text("black sneakers 42 to madina")
        val proposal = lastReply()
        assertTrue(proposal.contains("Pre-order: arrives in about 14 days"), proposal)
        assertTrue(proposal.contains("Total: GHS 375"), proposal)
        assertTrue(proposal.contains("Deposit to pay first: GHS 175 (50% of the pre-order)"), proposal)
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE deposit_minor = 17500 AND total_minor = 37500"))

        tapButton(orderButtonId("confirm"))
        assertTrue(lastReply().contains("Please pay the deposit of GHS 175 first"), lastReply())
        assertEquals(0, count("SELECT coalesce(sum(reserved), 0) FROM variant"))
    }

    @Test
    fun `service - a booking is a tapped free time with no address, and a time taken meanwhile is offered again (Phase C_3)`() {
        val hours = (1..7).joinToString(",", "[", "]") { """{"day":$it,"open":"00:00","close":"23:30"}""" }
        jdbc.sql("UPDATE business SET opening_hours = CAST('$hours' AS jsonb), service_capacity = 1").update()
        jdbc.sql(
            """
            WITH p AS (INSERT INTO product (id, business_id, code, name, price_minor, selling_mode, duration_minutes, service_at)
                       SELECT gen_random_uuid(), id, 'BRAIDS', 'Knotless braids', 30000, 'SERVICE', 180, 'SHOP' FROM business RETURNING id, business_id)
            INSERT INTO variant (id, business_id, product_id, option_values, stock) SELECT gen_random_uuid(), business_id, id, '{}', 0 FROM p
            """.trimIndent(),
        ).update()
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("BRAIDS", "knotless braids")), null, null, emptyList(), 0.9))
        text("I want to book knotless braids")
        val list = lastReply()
        assertTrue(list.contains("When would you like the Knotless braids? It takes 3 hours."), list)
        val slot = Regex("pick:SLOT:0:([0-9T:-]+)").find(list)!!.groupValues[1]

        clearInvocations(llmOperations)
        pickRow("pick:SLOT:0:$slot", "time")
        verifyNoInteractions(llmOperations)
        val proposal = lastReply()
        assertTrue(proposal.contains("When: "), proposal)
        assertTrue(proposal.contains("Where: at Ama's Closet"), proposal)
        assertTrue(proposal.contains("Total: GHS 300"), proposal)
        assertFalse(proposal.contains("Deliver to"), proposal)
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE scheduled_at IS NOT NULL AND service_location = 'SHOP' AND delivery_location IS NULL AND delivery_fee_minor = 0"))

        // Someone else books the same time before this customer confirms (capacity 1).
        jdbc.sql(
            """
            CREATE TEMP TABLE other AS SELECT * FROM customer_order;
            UPDATE other SET id = gen_random_uuid(), status = 'CONFIRMED', source_message_id = NULL;
            INSERT INTO customer_order SELECT * FROM other;
            DROP TABLE other
            """.trimIndent(),
        ).update()
        tapButton(orderButtonId("confirm"))
        assertTrue(lastReply().contains("Sorry, that time isn't free any more. When would you like the Knotless braids?"), lastReply())
        assertFalse(lastReply().contains("pick:SLOT:0:$slot\""), "the taken time is not offered again")
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'PENDING_CONFIRMATION'"))
    }

    private fun setRules(json: String) = jdbc.sql("UPDATE business SET rules = CAST(:r AS jsonb)").param("r", json).update()

    @Test
    fun `pickup - the customer chooses pickup by tap, pays no delivery and is told how to pay (Phase C_4)`() {
        setRules("""{"fulfilment":"BOTH","pickupAddress":"Oxford Street, Osu","payment":{"momoNetwork":"MTN","momoNumber":"0241234567","momoName":"Ama Mensah"}}""")
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", listOf("red"), "L", 1)), null, null, emptyList(), 0.9))
        text("1 red maxi dress size L")
        assertTrue(lastReply().contains("Would you like it delivered, or will you pick it up at Ama's Closet, Oxford Street, Osu?"), lastReply())

        clearInvocations(llmOperations)
        pickRow("pick:FULFIL:0:PICKUP", "I'll pick it up")
        verifyNoInteractions(llmOperations)
        val proposal = lastReply()
        assertTrue(proposal.contains("Pickup: Ama's Closet, Oxford Street, Osu"), proposal)
        assertTrue(proposal.contains("Total: GHS 260"), proposal)
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE pickup AND delivery_location IS NULL AND delivery_fee_minor = 0"))

        tapButton(orderButtonId("confirm"))
        assertTrue(lastReply().contains("Collect it at Ama's Closet, Oxford Street, Osu. You can pay by MTN MoMo to 0241234567 (Ama Mensah)."), lastReply())
    }

    @Test
    fun `a hand-off word passes the chat to the seller without the LLM (Phase C_4)`() {
        setRules("""{"handOffWords":["damaged"]}""")
        clearInvocations(llmOperations)
        text("The dress came damaged")
        verifyNoInteractions(llmOperations)
        assertTrue(lastReply().contains("I've passed your message to Ama's Closet"), lastReply())
        assertEquals(listOf("Customer wrote \"damaged\""), jdbc.sql("SELECT reason FROM handoff").query(String::class.java).list())
    }

    @Test
    fun `last price gets the fixed-price reply without the LLM, and the order carries on (Phase C_8)`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", listOf("red"), "L", 1)), null, null, emptyList(), 0.9))
        text("1 red maxi dress size L")
        assertTrue(lastReply().contains("What's your delivery address?"), lastReply())

        clearInvocations(llmOperations)
        text("last price?")
        verifyNoInteractions(llmOperations)
        assertTrue(lastReply().contains("Sorry, our prices are fixed, so that's already our best price. Would you like to go ahead?"), lastReply())
        assertEquals(0, count("SELECT count(*) FROM handoff"))

        text("Madina")
        assertTrue(lastReply().contains("1 × Maxi dress (red, size L)") && lastReply().contains("Total: GHS 285"), lastReply())
    }

    @Test
    fun `last price goes to the seller when the shop chose that (Phase C_8)`() {
        setRules("""{"haggling":"HAND_OFF"}""")
        clearInvocations(llmOperations)
        text("Please reduce the price of the maxi dress")
        verifyNoInteractions(llmOperations)
        assertTrue(lastReply().contains("I've passed your message to Ama's Closet"), lastReply())
        assertEquals(listOf("Asked for a lower price"), jdbc.sql("SELECT reason FROM handoff").query(String::class.java).list())
    }

    @Test
    fun `small orders are confirmed without asking when the seller chose that (Phase C_4)`() {
        setRules("""{"autoConfirmBelowMinor":30000}""")
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", listOf("red"), "L", 1)), "Madina", null, emptyList(), 0.9))
        text("1 red maxi dress size L to madina")
        val reply = lastReply()
        assertTrue(reply.contains("1 × Maxi dress (red, size L)") && reply.contains("Your order is confirmed ✅ Total: GHS 285."), reply)
        assertFalse(reply.contains("Yes, confirm"), reply)
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE status = 'CONFIRMED'"))
        assertEquals(1, count("SELECT coalesce(sum(reserved), 0) FROM variant"))
    }

    @Test
    fun `the seller's own wording and sign-off are used, with the total from the order (Phase C_5)`() {
        setRules("""{"autoConfirmBelowMinor":30000}""")
        jdbc.sql("UPDATE business SET voice = CAST(:v AS jsonb), messages = CAST(:m AS jsonb)")
            .param("v", """{"signOff":"– Ama"}""").param("m", """{"CONFIRMED":"Medaase! Your total is {total}.{payment}"}""").update()
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("DRS-MAXI", "maxi dress", listOf("red"), "L", 1)), "Madina", null, emptyList(), 0.9))
        text("1 red maxi dress size L to madina")
        val reply = lastReply()
        assertTrue(reply.contains("Total: GHS 285\\nMedaase! Your total is GHS 285. Ama's Closet will send you payment details shortly. – Ama\""), reply)
    }

    @Test
    fun `a customer's photo of a product gets its price and stock, and "it" then means that product (Phase C_7)`() {
        spotter.answer = com.orderassistant.photos.SpotAnswer("DRS-MAXI", true, listOf("NOT-A-CODE"))
        photo()
        val reply = lastReply()
        assertTrue(reply.contains("That looks like our Maxi dress. GHS 260") && reply.contains("Would you like to order it?"), reply)
        assertEquals(1, count("SELECT count(*) FROM photo_match WHERE product_code = 'DRS-MAXI' AND candidates = '{}' AND length(sha256) = 64"))
        assertEquals(1, spotter.calls.size)

        // No product named in the next message: the one we just talked about.
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem(null, "it", listOf("red"), "M", 1)), "Madina", null, emptyList(), 0.9))
        text("I want it in red, size M, to Madina")
        assertTrue(lastReply().contains("1 × Maxi dress (red, size M)"), lastReply())
    }

    @Test
    fun `a photo the model isn't sure of offers the likely products first, and invented codes are dropped (Phase C_7)`() {
        spotter.answer = com.orderassistant.photos.SpotAnswer("SND-LEA", false, listOf("MADE-UP", "SNK-AIR"))
        photo()
        val reply = lastReply()
        assertTrue(reply.contains("Thanks for the photo! Which of our items is it?") && reply.contains("Leather sandals") && reply.contains("Air sneakers"), reply)
        assertFalse(reply.contains("MADE-UP"), reply)
        // The guesses come first; the rest of the shop follows so a weak guess isn't the only choice.
        assertTrue(reply.indexOf("Leather sandals") < reply.indexOf("Maxi dress") && reply.indexOf("Air sneakers") < reply.indexOf("Maxi dress"), reply)
        assertEquals(1, count("SELECT count(*) FROM photo_match WHERE product_code IS NULL AND candidates = '{SND-LEA,SNK-AIR}'"))
    }

    @Test
    fun `a photo whose caption names a product is read like a message, and the vision model being down retries the turn (Phase C_7)`() {
        spotter.answer = com.orderassistant.photos.SpotAnswer(null, false, emptyList())
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, listOf(RequestedItem("SND-LEA", "sandals", listOf("brown"), "40", 1)), "Madina", null, emptyList(), 0.9))
        photo("2 of these sandals please, brown size 40, Madina")
        assertTrue(lastReply().contains("Leather sandals (brown, size 40)"), lastReply())

        spotter.answer = null
        val before = replies().size
        photo()
        assertEquals(before, replies().size, "no reply while the model is down")
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE direction = 'IN' AND modality = 'IMAGE' AND handled_at IS NULL"))
    }

    @Test
    fun `a tap-to-order link's product code picks the product (Phase C_7)`() {
        extractorReturns(CustomerIntent(IntentType.PLACE_ORDER, emptyList(), null, null, emptyList(), 0.9))
        text("Hi! I'd like to order Maxi dress (DRS-MAXI)")
        assertTrue(lastReply().contains("Maxi dress"), lastReply())
        assertTrue(lastReply().contains("colour", ignoreCase = true), lastReply())
    }
}
