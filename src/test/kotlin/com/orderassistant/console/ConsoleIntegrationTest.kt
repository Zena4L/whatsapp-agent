package com.orderassistant.console

import com.orderassistant.whatsapp.FakeGraphApi
import com.orderassistant.whatsapp.SignatureVerifier
import com.orderassistant.whatsapp.WebhookProcessor
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.hamcrest.Matchers.containsString
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.Base64
import java.util.UUID

/** Phase S, S.6: the seller console against real Postgres, with Spring Security on. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ConsoleIntegrationTest {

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
            registry.add("app.whatsapp.access-token") { "GLOBAL_TOKEN" }
            registry.add("app.whatsapp.graph-base-url") { graph.baseUrl }
            registry.add("app.whatsapp.graph-api-version") { "vTEST" }
            registry.add("app.whatsapp.echo-enabled") { "true" }
            registry.add("app.whatsapp.initial-backoff") { "1ms" }
            registry.add("app.console.manual-connect-enabled") { "true" }
            registry.add("app.console.encryption-key") { Base64.getEncoder().encodeToString(ByteArray(32) { 3 }) }
            registry.add("app.webhooks.poll-interval") { "1h" }
        }

        @AfterAll @JvmStatic fun stopGraph() = graph.close()
    }

    @Autowired lateinit var mvc: MockMvc
    private val jdbc: JdbcClient by lazy { com.orderassistant.ownerJdbc(postgres) }
    @Autowired lateinit var users: SellerUserRepository
    @Autowired lateinit var processor: WebhookProcessor

    @BeforeEach
    fun reset() {
        jdbc.sql(
            "TRUNCATE handoff, conversation_state, audio_asset, message_log, webhook_event, order_item, payment, customer_order, variant, product, delivery_zone, customer, whatsapp_account, seller_user, business CASCADE",
        ).update()
        graph.requests.clear()
    }

    // --- helpers -------------------------------------------------------------------------------------------

    private fun signUp(shop: String, email: String): SellerPrincipal {
        mvc.perform(
            post("/console/signup").with(csrf())
                .param("shopName", shop).param("displayName", "Owner").param("email", email).param("password", "long-enough-password"),
        ).andExpect(redirectedUrl("/console/connect"))
        return users.findByEmail(email)!!
    }

    private fun count(sql: String, vararg params: Pair<String, Any>): Int =
        jdbc.sql(sql).apply { params.forEach { (k, v) -> param(k, v) } }.query(Int::class.java).single()

    private fun addProduct(seller: SellerPrincipal, name: String, vararg extra: Pair<String, String>) {
        val req = post("/console/products").with(user(seller)).with(csrf()).param("name", name).param("price", "100")
        extra.forEach { (k, v) -> req.param(k, v) }
        mvc.perform(req).andExpect(redirectedUrl("/console/catalog"))
    }

    private fun productId(seller: SellerPrincipal, name: String): UUID =
        jdbc.sql("SELECT id FROM product WHERE business_id = :b AND name = :n").param("b", seller.businessId).param("n", name).query(UUID::class.java).single()

    // --- tests ---------------------------------------------------------------------------------------------

    @Test
    fun `console pages need a signed-in seller, webhooks stay public`() {
        mvc.perform(get("/console/catalog")).andExpect(status().is3xxRedirection).andExpect(redirectedUrl("/console/login"))
        mvc.perform(get("/console/login")).andExpect(status().isOk)
        mvc.perform(get("/webhooks/whatsapp").param("hub.mode", "subscribe").param("hub.verify_token", "verify").param("hub.challenge", "42"))
            .andExpect(status().isOk).andExpect(content().string("42"))
        mvc.perform(get("/actuator/env")).andExpect(status().is3xxRedirection)
    }

    @Test
    fun `sign up creates a shop that is not live, signs the seller in, and log in works`() {
        val result = mvc.perform(
            post("/console/signup").with(csrf())
                .param("shopName", "Ama's Closet").param("displayName", "Ama").param("email", "Ama@Shop.test").param("password", "long-enough-password"),
        ).andExpect(redirectedUrl("/console/connect")).andReturn()
        val session = result.request.getSession(false) as MockHttpSession
        mvc.perform(get("/console/connect").session(session)).andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Connect your WhatsApp number")))
        assertEquals(1, count("SELECT count(*) FROM business WHERE name = 'Ama''s Closet' AND NOT agent_enabled AND whatsapp_phone_number_id IS NULL"))
        assertFalse(jdbc.sql("SELECT password_hash FROM seller_user").query(String::class.java).single().contains("long-enough"))

        mvc.perform(post("/console/login").with(csrf()).param("email", "ama@shop.test").param("password", "long-enough-password"))
            .andExpect(redirectedUrl("/console"))
        mvc.perform(post("/console/login").with(csrf()).param("email", "ama@shop.test").param("password", "wrong-password"))
            .andExpect(redirectedUrl("/console/login?error"))

        // The same email can't sign up twice (case ignored).
        mvc.perform(
            post("/console/signup").with(csrf())
                .param("shopName", "Other").param("displayName", "X").param("email", "ama@SHOP.test").param("password", "long-enough-password"),
        ).andExpect(status().isOk).andExpect(content().string(org.hamcrest.Matchers.containsString("already an account")))
    }

    @Test
    fun `posts without a CSRF token are refused`() {
        val seller = signUp("Shop", "a@shop.test")
        mvc.perform(post("/console/products").with(user(seller)).param("name", "X").param("price", "1")).andExpect(status().isForbidden)
        assertEquals(0, count("SELECT count(*) FROM product"))
    }

    @Test
    fun `a seller can never read or change another shop's products`() {
        val a = signUp("Shop A", "a@shop.test")
        val b = signUp("Shop B", "b@shop.test")
        addProduct(b, "B's bag", "stock" to "4")
        val bBag = productId(b, "B's bag")

        mvc.perform(post("/console/products/$bBag/delete").with(user(a)).with(csrf())).andExpect(status().is3xxRedirection)
        assertEquals(1, count("SELECT count(*) FROM product WHERE id = :id AND active", "id" to bBag))

        mvc.perform(post("/console/products").with(user(a)).with(csrf()).param("id", bBag.toString()).param("name", "Stolen").param("price", "1"))
            .andExpect(status().is3xxRedirection)
        assertEquals(1, count("SELECT count(*) FROM product WHERE id = :id AND name = 'B''s bag' AND price_minor = 10000", "id" to bBag))

        mvc.perform(get("/console/catalog").with(user(a))).andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("B&#39;s bag"))))
        mvc.perform(get("/console/catalog").with(user(b))).andExpect(content().string(org.hamcrest.Matchers.containsString("B&#39;s bag")))
    }

    @Test
    fun `product edits never drop stock below what orders reserved`() {
        val seller = signUp("Shop", "a@shop.test")
        addProduct(seller, "Sneakers", "colours" to "Black, White", "sizes" to "41, 42", "stock" to "5")
        val id = productId(seller, "Sneakers")
        assertEquals(4, count("SELECT count(*) FROM variant WHERE product_id = :p AND stock = 5", "p" to id))

        // A confirmed order holds 3 black 41s.
        val black41 = jdbc.sql("SELECT id FROM variant WHERE product_id = :p AND colour = 'Black' AND size = '41'").param("p", id).query(UUID::class.java).single()
        val white42 = jdbc.sql("SELECT id FROM variant WHERE product_id = :p AND colour = 'White' AND size = '42'").param("p", id).query(UUID::class.java).single()
        jdbc.sql("UPDATE variant SET reserved = 3 WHERE id = :v").param("v", black41).update()
        val customer = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer (id, business_id, wa_user_id) VALUES (:c, :b, 'x')").param("c", customer).param("b", seller.businessId).update()
        val order = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer_order (id, business_id, customer_id, status, total_minor) VALUES (:o, :b, :c, 'CONFIRMED', 30000)")
            .param("o", order).param("b", seller.businessId).param("c", customer).update()
        jdbc.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:i, :b, :o, :v, 3, 10000)")
            .param("i", UUID.randomUUID()).param("b", seller.businessId).param("o", order).param("v", black41).update()

        // Seller sets black 41 to 1 and drops White and size 42 entirely.
        mvc.perform(
            post("/console/products").with(user(seller)).with(csrf())
                .param("id", id.toString()).param("name", "Sneakers").param("price", "120").param("colours", "Black").param("sizes", "41")
                .param("stock", "0").param("stock_$black41", "1"),
        ).andExpect(redirectedUrl("/console/catalog"))

        assertEquals(3, count("SELECT stock FROM variant WHERE id = :v", "v" to black41), "never below reserved")
        assertEquals(0, count("SELECT count(*) FROM variant WHERE id = :v", "v" to white42), "unused option deleted")
        assertEquals(1, count("SELECT count(*) FROM variant WHERE product_id = :p", "p" to id))
        assertEquals(12000, count("SELECT price_minor FROM product WHERE id = :p", "p" to id))

        // Removing the product hides it but keeps it for the order.
        mvc.perform(post("/console/products/$id/delete").with(user(seller)).with(csrf()))
        assertEquals(1, count("SELECT count(*) FROM product WHERE id = :p AND NOT active", "p" to id))
    }

    @Test
    fun `CSV import adds new products and updates ones with the same name`() {
        val seller = signUp("Shop", "a@shop.test")
        addProduct(seller, "Tote bag", "stock" to "1")
        val csv = "name,price,colours,sizes,stock\nAir Max,450,Black;White,41;42,2\ntote BAG,130,,,9\nBroken,abc,,,1\n"
        mvc.perform(
            multipart("/console/products/import").file(MockMultipartFile("file", "p.csv", "text/csv", csv.toByteArray()))
                .with(user(seller)).with(csrf()),
        ).andExpect(redirectedUrl("/console/catalog"))
        assertEquals(2, count("SELECT count(*) FROM product WHERE business_id = :b AND active", "b" to seller.businessId))
        assertEquals(4, count("SELECT count(*) FROM variant v JOIN product p ON p.id = v.product_id WHERE p.name = 'Air Max' AND v.stock = 2"))
        // Matched by name, case ignored; the file's spelling wins.
        assertEquals(13000, count("SELECT price_minor FROM product WHERE name = 'tote BAG'"))
        assertEquals(9, count("SELECT stock FROM variant v JOIN product p ON p.id = v.product_id WHERE p.name = 'tote BAG'"))
    }

    @Test
    fun `go live needs a number, a product, a delivery area and a test order`() {
        val seller = signUp("Shop", "a@shop.test")
        mvc.perform(post("/console/live").with(user(seller)).with(csrf()).param("live", "true"))
        assertEquals(0, count("SELECT count(*) FROM business WHERE agent_enabled"))

        mvc.perform(post("/console/connect/manual").with(user(seller)).with(csrf()).param("phoneNumberId", "1000001"))
        addProduct(seller, "Bag")
        mvc.perform(post("/console/zones").with(user(seller)).with(csrf()).param("name", "Osu").param("fee", "20"))
        mvc.perform(post("/console/live").with(user(seller)).with(csrf()).param("live", "true"))
        assertEquals(0, count("SELECT count(*) FROM business WHERE agent_enabled"), "no test order yet")

        jdbc.sql("UPDATE business SET test_order_confirmed_at = now() WHERE id = :b").param("b", seller.businessId).update()
        mvc.perform(post("/console/live").with(user(seller)).with(csrf()).param("live", "true"))
        assertEquals(1, count("SELECT count(*) FROM business WHERE agent_enabled"))
        mvc.perform(post("/console/live").with(user(seller)).with(csrf()).param("live", "false"))
        assertEquals(0, count("SELECT count(*) FROM business WHERE agent_enabled"))
    }

    @Test
    fun `delivery settings - nationwide by bus or specific locations, and areas (P D_9)`() {
        val seller = signUp("Delivery Shop", "delivery@shop.test")
        val other = signUp("Other Shop", "other-delivery@shop.test")
        fun rules(b: UUID = seller.businessId) = jdbc.sql("SELECT delivery_coverage || ':' || station_fee_minor FROM business WHERE id = :b")
            .param("b", b).query(String::class.java).single()
        assertEquals("NATIONWIDE:0", rules(), "new shops deliver nationwide, free to the bus station")

        mvc.perform(post("/console/delivery").with(user(seller)).with(csrf()).param("coverage", "NATIONWIDE").param("stationFee", "lots"))
        assertEquals("NATIONWIDE:0", rules(), "a bad fee saves nothing")
        mvc.perform(post("/console/delivery").with(user(seller)).with(csrf()).param("coverage", "NATIONWIDE").param("stationFee", "20"))
            .andExpect(status().is3xxRedirection)
        assertEquals("NATIONWIDE:2000", rules())
        mvc.perform(post("/console/delivery").with(user(seller)).with(csrf()).param("coverage", "SPECIFIC_LOCATIONS").param("stationFee", ""))
        assertEquals("SPECIFIC_LOCATIONS:2000", rules(), "the station fee is kept for switching back")
        mvc.perform(post("/console/delivery").with(user(seller)).with(csrf()).param("coverage", "EVERYWHERE"))
        assertEquals("SPECIFIC_LOCATIONS:2000", rules())
        assertEquals("NATIONWIDE:0", rules(other.businessId), "another shop is untouched")

        mvc.perform(post("/console/zones").with(user(seller)).with(csrf()).param("name", "Osu").param("fee", "20"))
        mvc.perform(get("/console/catalog").with(user(seller)))
            .andExpect(status().isOk)
            .andExpect(content().string(containsString("Only specific locations")))
            .andExpect(content().string(containsString("Fee to the bus station")))
            .andExpect(content().string(containsString("The places you deliver to, each with its fee.")))
            .andExpect(content().string(containsString("Osu")))
    }

    @Test
    fun `a connected number routes webhooks to its shop and replies with the shop's own token, stored encrypted`() {
        val seller = signUp("Shop", "a@shop.test")
        mvc.perform(
            post("/console/connect/manual").with(user(seller)).with(csrf())
                .param("phoneNumberId", "1000002").param("displayPhone", "+233 24 000 0000").param("accessToken", "SHOP_TOKEN"),
        ).andExpect(redirectedUrl("/console/connect"))
        val stored = jdbc.sql("SELECT access_token_enc FROM whatsapp_account").query(String::class.java).single()
        assertNotEquals("SHOP_TOKEN", stored)
        assertFalse(stored.contains("SHOP_TOKEN"))

        // Another shop can't take the same number.
        val other = signUp("Other", "b@shop.test")
        mvc.perform(post("/console/connect/manual").with(user(other)).with(csrf()).param("phoneNumberId", "1000002"))
        assertEquals(1, count("SELECT count(*) FROM whatsapp_account"))

        // Not live, so the agent stays out of it; the echo (on in this test) answers with the shop's token.
        val body = """
            {"object":"whatsapp_business_account","entry":[{"id":"WABA","changes":[{"field":"messages","value":{
              "messaging_product":"whatsapp","metadata":{"display_phone_number":"233240000000","phone_number_id":"1000002"},
              "contacts":[{"profile":{"name":"Kofi"},"wa_id":"233200000001"}],
              "messages":[{"from":"233200000001","id":"wamid.C1","timestamp":"1798675200","type":"text","text":{"body":"hi"}}]}}]}]}
        """.trimIndent().toByteArray()
        mvc.perform(
            post("/webhooks/whatsapp").contentType(MediaType.APPLICATION_JSON).content(body)
                .header(SignatureVerifier.HEADER, "sha256=" + SignatureVerifier(SECRET).sign(body)),
        ).andExpect(status().isOk)
        while (processor.processNext()) { }

        val sent = graph.requests.single { it.path.endsWith("/1000002/messages") && it.body.contains("You said: hi") }
        assertEquals(listOf("Bearer SHOP_TOKEN"), sent.headers["Authorization"])
        assertEquals(1, count("SELECT count(*) FROM customer WHERE business_id = :b", "b" to seller.businessId))
    }

    @Test
    fun `the greeting preview is written by the reply composer`() {
        val seller = signUp("Shop", "a@shop.test")
        mvc.perform(post("/console/profile/preview").with(user(seller)).with(csrf()).header("HX-Request", "true").param("name", "Kofi Kicks"))
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("order assistant for Kofi Kicks")))
    }
}
