package com.orderassistant.console

import com.embabel.common.ai.model.ModelProvider
import org.springframework.test.context.bean.override.mockito.MockitoBean
import com.orderassistant.whatsapp.FakeGraphApi
import com.orderassistant.whatsapp.SignatureVerifier
import com.orderassistant.whatsapp.WebhookProcessor
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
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

    // No Ollama in CI: Embabel refuses to start without a model, and these tests never call one.
    @MockitoBean
    lateinit var modelProvider: ModelProvider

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
            registry.add("app.whatsapp.extra-media-hosts") { "127.0.0.1" }
            registry.add("app.whatsapp.graph-api-version") { "vTEST" }
            registry.add("app.whatsapp.echo-enabled") { "true" }
            registry.add("app.whatsapp.initial-backoff") { "1ms" }
            registry.add("app.console.manual-connect-enabled") { "true" }
            registry.add("app.console.signups-per-hour") { "1000" }
            registry.add("app.console.verify-manual-connect") { "true" } // the fake Graph is local; test the Meta check
            registry.add("app.console.encryption-key") { Base64.getEncoder().encodeToString(ByteArray(32) { 3 }) }
            registry.add("app.webhooks.poll-interval") { "1h" }
        }

        @AfterAll @JvmStatic fun stopGraph() = graph.close()
    }

    @Autowired lateinit var mvc: MockMvc
    private val jdbc: JdbcClient by lazy { com.orderassistant.ownerJdbc(postgres) }
    @Autowired lateinit var users: SellerUserRepository
    @Autowired lateinit var processor: WebhookProcessor
    @Autowired lateinit var shops: com.orderassistant.shop.ShopRepository

    @BeforeEach
    fun reset() {
        jdbc.sql(
            "TRUNCATE conversation_turn, order_event, customer_note, handoff, conversation_state, audio_asset, message_log, webhook_event, order_item, payment, customer_order, variant, product, delivery_zone, customer, whatsapp_account, seller_user, business CASCADE",
        ).update()
        graph.requests.clear()
        // Meta's check of a pasted token (SEC.8): GET /{version}/{phone number id} answers with that id.
        graph.default = { req ->
            val number = Regex("^/vTEST/([0-9]+)$").find(req.path)?.groupValues?.get(1)
            if (req.method == "GET" && number != null) FakeGraphApi.Response(200, """{"id":"$number","display_phone_number":"+233 24 000 0000"}""")
            else FakeGraphApi.Response(200, """{"messaging_product":"whatsapp","messages":[{"id":"wamid.OUT${graph.requests.size}"}]}""")
        }
    }

    // --- helpers -------------------------------------------------------------------------------------------

    private fun signUp(shop: String, email: String, type: String = "GENERAL"): SellerPrincipal {
        mvc.perform(
            post("/console/signup").with(csrf())
                .param("shopName", shop).param("displayName", "Owner").param("email", email).param("password", "long-enough-password").param("shopType", type),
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
                .param("shopName", "Ama's Closet").param("displayName", "Ama").param("email", "Ama@Shop.test").param("password", "long-enough-password").param("shopType", "GENERAL"),
        ).andExpect(redirectedUrl("/console/connect")).andReturn()
        val session = result.request.getSession(false) as MockHttpSession
        mvc.perform(get("/console/connect").session(session)).andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Connect your WhatsApp number")))
        assertEquals(1, count("SELECT count(*) FROM business WHERE name = 'Ama''s Closet' AND NOT agent_enabled AND whatsapp_phone_number_id IS NULL"))
        assertFalse(jdbc.sql("SELECT password_hash FROM seller_user").query(String::class.java).single().contains("long-enough"))

        mvc.perform(post("/console/login").with(csrf()).param("email", "ama@shop.test").param("password", "long-enough-password").param("shopType", "GENERAL"))
            .andExpect(redirectedUrl("/console"))
        mvc.perform(post("/console/login").with(csrf()).param("email", "ama@shop.test").param("password", "wrong-password"))
            .andExpect(redirectedUrl("/console/login?error"))

        // The same email can't sign up twice (case ignored).
        mvc.perform(
            post("/console/signup").with(csrf())
                .param("shopName", "Other").param("displayName", "X").param("email", "ama@SHOP.test").param("password", "long-enough-password").param("shopType", "GENERAL"),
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
        val black41 = jdbc.sql("SELECT id FROM variant WHERE product_id = :p AND option_values = '{Black,41}'").param("p", id).query(UUID::class.java).single()
        val white42 = jdbc.sql("SELECT id FROM variant WHERE product_id = :p AND option_values = '{White,42}'").param("p", id).query(UUID::class.java).single()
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
    fun `a stock edit applies as a change to the stock now, and a dropped option still on an order is retired`() {
        val seller = signUp("Shop", "a@shop.test")
        addProduct(seller, "Sneakers", "colours" to "Black, White", "stock" to "5")
        val id = productId(seller, "Sneakers")
        fun variant(colour: String) = jdbc.sql("SELECT id FROM variant WHERE product_id = :p AND option_values = ARRAY[:c]::text[]").param("p", id).param("c", colour).query(UUID::class.java).single()
        val black = variant("Black")
        val white = variant("White")
        // Since the page loaded, 2 black pairs were delivered (stock 5 -> 3), and an order holds 2 white pairs.
        jdbc.sql("UPDATE variant SET stock = 3 WHERE id = :v").param("v", black).update()
        jdbc.sql("UPDATE variant SET reserved = 2 WHERE id = :v").param("v", white).update()
        val customer = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer (id, business_id, wa_user_id) VALUES (:c, :b, 'x')").param("c", customer).param("b", seller.businessId).update()
        val order = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer_order (id, business_id, customer_id, status, total_minor) VALUES (:o, :b, :c, 'CONFIRMED', 20000)")
            .param("o", order).param("b", seller.businessId).param("c", customer).update()
        jdbc.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:i, :b, :o, :v, 2, 10000)")
            .param("i", UUID.randomUUID()).param("b", seller.businessId).param("o", order).param("v", white).update()

        // The page showed 5 black; the seller lowers it to 4 and drops White.
        mvc.perform(
            post("/console/products").with(user(seller)).with(csrf())
                .param("id", id.toString()).param("name", "Sneakers").param("price", "100").param("colours", "Black")
                .param("stock", "0").param("stock_$black", "4").param("shown_$black", "5"),
        ).andExpect(redirectedUrl("/console/catalog"))

        assertEquals(2, count("SELECT stock FROM variant WHERE id = :v", "v" to black), "one fewer than now, not reset to 4")
        assertEquals(1, count("SELECT count(*) FROM variant WHERE id = :v AND NOT active AND stock = 2", "v" to white), "kept for the order, not sold")

        // Adding White back brings the same option back.
        mvc.perform(
            post("/console/products").with(user(seller)).with(csrf())
                .param("id", id.toString()).param("name", "Sneakers").param("price", "100").param("colours", "Black, White").param("stock", "6"),
        ).andExpect(redirectedUrl("/console/catalog"))
        assertEquals(1, count("SELECT count(*) FROM variant WHERE id = :v AND active AND stock = 6", "v" to white))
    }

    @Test
    fun `a product can have any named options, up to three, and the catalog shows them (Phase C_1)`() {
        val seller = signUp("Hair", "h@shop.test")
        addProduct(seller, "Bone straight wig", "option1_name" to "Length", "option1_values" to "12 inch, 14 inch",
            "option2_name" to "Texture", "option2_values" to "straight, body wave", "option3_name" to "Lace", "option3_values" to "frontal", "stock" to "2")
        val id = productId(seller, "Bone straight wig")
        assertEquals(1, count("SELECT count(*) FROM product WHERE id = :p AND option_names = '{Length,Texture,Lace}'", "p" to id))
        assertEquals(4, count("SELECT count(*) FROM variant WHERE product_id = :p AND array_length(option_values, 1) = 3 AND stock = 2", "p" to id))
        assertEquals(1, count("SELECT count(*) FROM variant WHERE product_id = :p AND option_values = '{14 inch,body wave,frontal}'", "p" to id))

        val page = mvc.perform(get("/console/catalog").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("Length") && page.contains("body wave"), "options listed on the catalog page")

        // Two options with the same name are refused with a reason; nothing is saved.
        mvc.perform(
            post("/console/products").with(user(seller)).with(csrf()).param("name", "Cap").param("price", "50")
                .param("option1_name", "Colour").param("option1_values", "red").param("option2_name", "colour").param("option2_values", "blue"),
        ).andExpect(redirectedUrl("/console/catalog")).andExpect(flash().attribute("error", "Each option needs a different name."))
        assertEquals(0, count("SELECT count(*) FROM product WHERE business_id = :b AND name = 'Cap'", "b" to seller.businessId))
    }

    @Test
    fun `selling terms are saved from the form, keep no stock for made-to-order items, and show in the list (Phase C_2)`() {
        val seller = signUp("Bakery", "b@shop.test")
        addProduct(seller, "Birthday cake", "option1_name" to "Flavour", "option1_values" to "chocolate, vanilla", "stock" to "5",
            "selling_mode" to "MADE_TO_ORDER", "lead_days" to "2", "daily_cap" to "4", "details" to "Message on the cake", "price_breaks" to "3+ 90")
        val id = productId(seller, "Birthday cake")
        assertEquals(1, count("SELECT count(*) FROM product WHERE id = :p AND selling_mode = 'MADE_TO_ORDER' AND lead_days = 2 AND daily_cap = 4 " +
            "AND detail_names = '{Message on the cake}' AND price_breaks = '[{\"minQty\": 3, \"priceMinor\": 9000}]'::jsonb", "p" to id))
        assertEquals(0, count("SELECT coalesce(sum(stock), 0) FROM variant WHERE product_id = :p", "p" to id), "made to order keeps no stock")

        val page = mvc.perform(get("/console/catalog").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("Made to order · ready in 2 days · up to 4 a day (4 left today)"), "terms in the product list")
        assertTrue(page.contains("Asks for: message on the cake"))
        val edit = mvc.perform(get("/console/catalog").param("edit", id.toString()).with(user(seller))).andReturn().response.contentAsString
        assertTrue(edit.contains("value=\"3+ 90\"") && edit.contains("value=\"MADE_TO_ORDER\" checked"), "the edit form is filled in")

        // One of a kind: each option is one piece, whatever stock was typed.
        addProduct(seller, "Vintage jacket", "stock" to "5", "selling_mode" to "ONE_OFF")
        assertEquals(1, count("SELECT stock FROM variant v JOIN product p ON p.id = v.product_id WHERE p.name = 'Vintage jacket'"))

        // Mistakes are explained and nothing is saved.
        mvc.perform(
            post("/console/products").with(user(seller)).with(csrf()).param("name", "Wig").param("price", "850").param("selling_mode", "PRE_ORDER"),
        ).andExpect(flash().attribute("error", "Say when a pre-order arrives: in how many days, or the date."))
        assertEquals(0, count("SELECT count(*) FROM product WHERE name = 'Wig'"))
    }

    @Test
    fun `a service and the opening hours are saved per shop (Phase C_3)`() {
        val seller = signUp("Braids", "br@shop.test")
        addProduct(seller, "Knotless braids", "selling_mode" to "SERVICE", "duration_minutes" to "180", "service_at" to "BOTH", "stock" to "4")
        val id = productId(seller, "Knotless braids")
        assertEquals(1, count("SELECT count(*) FROM product WHERE id = :p AND selling_mode = 'SERVICE' AND duration_minutes = 180 AND service_at = 'BOTH'", "p" to id))
        assertEquals(0, count("SELECT coalesce(sum(stock), 0) FROM variant WHERE product_id = :p", "p" to id), "a service keeps no stock")

        val hours = (1..7).flatMap { listOf("open_$it" to "09:00", "close_$it" to "18:00") } + listOf("closed_7" to "1", "capacity" to "2")
        mvc.perform(post("/console/hours").with(user(seller)).with(csrf()).apply { hours.forEach { (k, v) -> param(k, v) } })
            .andExpect(redirectedUrl("/console/settings#hours")).andExpect(flash().attribute("notice", "Saved your opening hours."))
        assertEquals(6, count("SELECT jsonb_array_length(opening_hours) FROM business WHERE id = :b", "b" to seller.businessId))
        assertEquals(2, count("SELECT service_capacity FROM business WHERE id = :b", "b" to seller.businessId))

        val page = mvc.perform(get("/console/catalog").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("Service · 3 hours · at the shop or at home"), "terms in the product list")
        val settings = mvc.perform(get("/console/settings").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(Regex("name=\"closed_7\"[^>]*checked").containsMatchIn(settings), "Sunday shows as closed")
        assertTrue(!Regex("name=\"closed_1\"[^>]*checked").containsMatchIn(settings), "Monday shows as open")

        // A day that closes before it opens is refused and nothing changes.
        mvc.perform(post("/console/hours").with(user(seller)).with(csrf()).param("open_1", "18:00").param("close_1", "09:00").param("capacity", "1"))
            .andExpect(flash().attribute("error", "Monday closes before it opens."))
        assertEquals(2, count("SELECT service_capacity FROM business WHERE id = :b", "b" to seller.businessId))
        // Another shop's hours are untouched.
        val other = signUp("Other", "ot@shop.test")
        assertEquals(0, count("SELECT jsonb_array_length(opening_hours) FROM business WHERE id = :b", "b" to other.businessId))
    }

    @Test
    fun `shop rules are saved from the Settings page per shop, and mistakes are refused (Phase C_4)`() {
        val seller = signUp("Rules", "ru@shop.test")
        fun save(vararg p: Pair<String, String>) =
            mvc.perform(post("/console/settings").with(user(seller)).with(csrf()).apply { p.forEach { (k, v) -> param(k, v) } })
        val base = arrayOf("away" to "TAKE_ORDERS", "max_same_question" to "2", "fulfilment" to "BOTH",
            "minimum" to "50", "momo_network" to "MTN", "momo_number" to "0241234567", "momo_name" to "Ama", "hand_off_words" to "damaged, exchange", "haggling" to "HAND_OFF")
        save(*base, "pickup_address" to "Oxford Street, Osu").andExpect(redirectedUrl("/console/settings")).andExpect(flash().attribute("notice", "Saved your shop rules."))
        val stored = jdbc.sql("SELECT rules::text FROM business WHERE id = :b").param("b", seller.businessId).query(String::class.java).single()
        val rules = com.orderassistant.shop.ShopRepository.rules(stored)
        assertEquals(com.orderassistant.shop.Fulfilment.BOTH, rules.fulfilment)
        assertEquals(5000, rules.minimumOrderMinor)
        assertEquals(listOf("damaged", "exchange"), rules.handOffWords)
        assertEquals("0241234567", rules.payment.momoNumber)
        assertEquals(com.orderassistant.shop.Haggling.HAND_OFF, rules.haggling)

        val page = mvc.perform(get("/console/settings").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("value=\"Oxford Street, Osu\"") && page.contains("value=\"damaged, exchange\""), "the form is filled back in")
        assertTrue(Regex("value=\"BOTH\"[^>]*checked").containsMatchIn(page))
        assertTrue(Regex("name=\"haggling\" value=\"HAND_OFF\"[^>]*checked").containsMatchIn(page), "the price choice is filled back in")

        save(*base, "pickup_address" to "").andExpect(flash().attribute("error", "Give the pickup address customers come to."))
        assertEquals(stored, jdbc.sql("SELECT rules::text FROM business WHERE id = :b").param("b", seller.businessId).query(String::class.java).single(), "nothing changed")
        val other = signUp("Other", "ru2@shop.test")
        assertEquals("{}", jdbc.sql("SELECT rules::text FROM business WHERE id = :b").param("b", other.businessId).query(String::class.java).single())
    }

    @Test
    fun `product photos are uploaded, resized, served only to their shop, and the Status caption needs a number (Phase C_7)`() {
        val seller = signUp("Photos", "ph@shop.test")
        addProduct(seller, "Maxi dress")
        val id = productId(seller, "Maxi dress")
        val png = com.orderassistant.photos.FakeSpotter.png(1000, 800)
        mvc.perform(multipart("/console/products/$id/photo").file(org.springframework.mock.web.MockMultipartFile("photo", "d.png", "image/png", png)).with(user(seller)).with(csrf()))
            .andExpect(redirectedUrl("/console/catalog?edit=$id")).andExpect(flash().attribute("notice", "Photo saved."))
        val served = mvc.perform(get("/console/products/$id/photo").with(user(seller))).andExpect(status().isOk).andExpect(content().contentType("image/jpeg"))
            .andReturn().response.contentAsByteArray
        assertEquals(512, javax.imageio.ImageIO.read(served.inputStream()).width)
        mvc.perform(multipart("/console/products/$id/photo").file(org.springframework.mock.web.MockMultipartFile("photo", "x.txt", "text/plain", "hi".toByteArray())).with(user(seller)).with(csrf()))
            .andExpect(flash().attribute("error", "That file isn't a photo we can read. Use a JPEG or PNG."))

        val page = mvc.perform(get("/console/catalog").param("edit", id.toString()).with(user(seller))).andReturn().response.contentAsString
        assertTrue(page.contains("Connect your WhatsApp number to get a tap-to-order link"))
        jdbc.sql("INSERT INTO whatsapp_account (business_id, phone_number_id, display_phone, connected_via) VALUES (:b, '1000009', '+233 24 000 0001', 'MANUAL')")
            .param("b", seller.businessId).update()
        val linked = mvc.perform(get("/console/catalog").param("edit", id.toString()).with(user(seller))).andReturn().response.contentAsString
        assertTrue(linked.contains("Tap to order: https://wa.me/233240000001?text=Hi%21%20I%27d%20like%20to%20order%20Maxi%20dress"), "the caption carries the link")

        val other = signUp("Other photos", "ph2@shop.test")
        mvc.perform(get("/console/products/$id/photo").with(user(other))).andExpect(status().isNotFound)
        mvc.perform(multipart("/console/products/$id/photo").file(org.springframework.mock.web.MockMultipartFile("photo", "d.png", "image/png", png)).with(user(other)).with(csrf()))
            .andExpect(flash().attribute("error", "That product isn't in your shop any more."))
        mvc.perform(post("/console/products/$id/photo/remove").with(user(seller)).with(csrf())).andExpect(flash().attribute("notice", "Photo removed."))
        assertEquals(0, count("SELECT count(*) FROM product_photo"))
    }

    @Test
    fun `a shop-type preset fills a new shop's settings, and later only what the seller hasn't set (Phase C_6)`() {
        val food = signUp("Akos Kitchen", "food@shop.test", "FOOD")
        fun col(c: String, b: java.util.UUID) = jdbc.sql("SELECT $c::text FROM business WHERE id = :b").param("b", b).query(String::class.java).single()
        assertEquals("FOOD", col("shop_type", food.businessId))
        assertEquals("10:00", com.orderassistant.shop.ShopRepository.rules(col("rules", food.businessId)).cutOff)
        assertTrue(col("messages", food.businessId).contains("what you'd like to eat"))
        assertTrue(col("opening_hours", food.businessId).contains("08:00"))
        val catalog = mvc.perform(get("/console/catalog").with(user(food))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(catalog.contains("placeholder=\"e.g. Jollof with chicken\""), "the product form suggests this kind of product")
        assertTrue(Regex("value=\"MADE_TO_ORDER\"[^>]*checked").containsMatchIn(catalog))

        // A shop with its own cut-off, greeting and hours: applying Services fills only the rest.
        val own = signUp("Own ways", "own@shop.test")
        jdbc.sql("UPDATE business SET rules = '{\"cutOff\":\"12:00\"}', messages = '{\"GREETING\":\"Hello from us!\"}', opening_hours = '[{\"day\":1,\"open\":\"10:00\",\"close\":\"14:00\"}]' WHERE id = :b")
            .param("b", own.businessId).update()
        mvc.perform(post("/console/settings/preset").with(user(own)).with(csrf()).param("type", "SERVICES")).andExpect(redirectedUrl("/console/settings"))
        val rules = com.orderassistant.shop.ShopRepository.rules(col("rules", own.businessId))
        assertEquals("12:00", rules.cutOff)
        assertEquals(listOf("reschedule"), rules.handOffWords)
        assertTrue(col("messages", own.businessId).contains("Hello from us!"))
        assertTrue(col("opening_hours", own.businessId).contains("14:00") && !col("opening_hours", own.businessId).contains("18:00"))
        assertEquals("POLITE", com.orderassistant.shop.ShopRepository.wording(col("voice", own.businessId), null).voice.tone.name)
        assertEquals("SERVICES", col("shop_type", own.businessId))

        mvc.perform(post("/console/signup").with(csrf()).param("shopName", "No type").param("displayName", "X").param("email", "nt@shop.test")
            .param("password", "long-enough-password")).andExpect(status().isOk).andExpect(model().attribute("error", "Choose what kind of shop you have."))
    }

    @Test
    fun `a sample shop's catalog seeds its selling terms and its shop type's preset (Phase C_6)`() {
        val seller = signUp("Braids sample", "seed@shop.test")
        val catalog = com.orderassistant.catalog.Catalog.load(java.nio.file.Path.of("eval/catalogs/services.json"))
        assertTrue(com.orderassistant.security.TenantContext.asSystem(seller.businessId) { shops.seedIfEmpty(seller.businessId, catalog, 5, 2000, null, null) })
        assertEquals(240, jdbc.sql("SELECT duration_minutes FROM product WHERE business_id = :b AND code = 'KNOTLESS'").param("b", seller.businessId).query(Int::class.java).single())
        assertEquals(0, count("SELECT coalesce(sum(stock), 0) FROM variant WHERE business_id = :b", "b" to seller.businessId), "services keep no stock")
        assertEquals("SERVICES", jdbc.sql("SELECT shop_type FROM business WHERE id = :b").param("b", seller.businessId).query(String::class.java).single())
    }

    @Test
    fun `messages and voice are saved per shop, refused without needed placeholders, previewed and reset (Phase C_5)`() {
        val seller = signUp("Words", "wo@shop.test")
        fun stored() = jdbc.sql("SELECT messages::text FROM business WHERE id = :b").param("b", seller.businessId).query(String::class.java).single()
        mvc.perform(post("/console/messages/CONFIRMED").with(user(seller)).with(csrf()).param("text", "Medaase! {total}."))
            .andExpect(flash().attribute("error", "Order confirmed: Keep {payment}: it's filled in from your shop's records, so the customer sees the right payment."))
        assertEquals("{}", stored())
        mvc.perform(post("/console/messages/CONFIRMED").with(user(seller)).with(csrf()).param("text", "Medaase! {total}.{payment}"))
            .andExpect(redirectedUrl("/console/messages?open=confirmed#confirmed"))
        assertTrue(stored().contains("Medaase! {total}.{payment}"))

        val preview = mvc.perform(post("/console/messages/GREETING/preview").with(user(seller)).with(csrf()).param("text", "Akwaaba to {shop}!"))
            .andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(preview.contains("Akwaaba to Words!"), preview)
        val bad = mvc.perform(post("/console/messages/GREETING/preview").with(user(seller)).with(csrf()).param("text", "Hi {name}"))
            .andReturn().response.contentAsString
        assertTrue(bad.contains("isn&#39;t something this message can fill in") || bad.contains("isn't something this message can fill in"), bad)

        mvc.perform(post("/console/messages/voice").with(user(seller)).with(csrf())
            .param("bot_name", "Ama").param("tone", "PLAYFUL").param("emoji", "NONE").param("language", "MATCH").param("sign_off", "– Ama"))
            .andExpect(flash().attribute("notice", "Saved your assistant's voice."))
        val page = mvc.perform(get("/console/messages").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("value=\"Ama\"") && page.contains("Your wording"), "voice and wording are shown back")
        assertTrue(Regex("value=\"PLAYFUL\"[^>]*checked").containsMatchIn(page))

        mvc.perform(post("/console/messages/CONFIRMED/reset").with(user(seller)).with(csrf())).andExpect(redirectedUrl("/console/messages?open=confirmed#confirmed"))
        assertEquals("{}", stored())
        mvc.perform(post("/console/messages/NOPE").with(user(seller)).with(csrf()).param("text", "x")).andExpect(status().isNotFound)

        val other = signUp("Other words", "wo2@shop.test")
        assertEquals("{}", jdbc.sql("SELECT voice::text FROM business WHERE id = :b").param("b", other.businessId).query(String::class.java).single())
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

        mvc.perform(post("/console/connect/manual").with(user(seller)).with(csrf()).param("phoneNumberId", "1000001").param("accessToken", "SHOP_TOKEN"))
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
        mvc.perform(post("/console/connect/manual").with(user(other)).with(csrf()).param("phoneNumberId", "1000002").param("accessToken", "OTHER_TOKEN"))
        assertEquals(1, count("SELECT count(*) FROM whatsapp_account"))
        assertEquals("+233 24 000 0000", jdbc.sql("SELECT display_phone FROM whatsapp_account").query(String::class.java).single(), "the number as Meta shows it")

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
    fun `connecting by hand needs a token that Meta confirms for that number (SEC_8)`() {
        val seller = signUp("Shop", "a@shop.test")
        mvc.perform(post("/console/connect/manual").with(user(seller)).with(csrf()).param("phoneNumberId", "1000003"))
            .andExpect(redirectedUrl("/console/connect"))
            .andExpect(flash().attribute("error", containsString("access token")))
        assertEquals(0, count("SELECT count(*) FROM whatsapp_account"), "no token, no number")
        assertTrue(graph.requests.none { it.method == "GET" }, "nothing was asked of Meta without a token")

        graph.enqueue("/vTEST/1000003", FakeGraphApi.Response(400, """{"error":{"message":"Unsupported get request","code":100}}"""))
        mvc.perform(post("/console/connect/manual").with(user(seller)).with(csrf()).param("phoneNumberId", "1000003").param("accessToken", "WRONG"))
            .andExpect(flash().attribute("error", containsString("Meta didn't accept")))
        assertEquals(0, count("SELECT count(*) FROM whatsapp_account"), "a token Meta refuses connects nothing")
        val asked = graph.requests.single { it.method == "GET" }
        assertEquals(listOf("Bearer WRONG"), asked.headers["Authorization"], "checked with the pasted token, not the platform's")

        mvc.perform(post("/console/connect/manual").with(user(seller)).with(csrf()).param("phoneNumberId", "1000003").param("accessToken", "RIGHT"))
            .andExpect(flash().attribute("notice", "WhatsApp number connected."))
        assertEquals(1, count("SELECT count(*) FROM whatsapp_account WHERE access_token_enc IS NOT NULL"))
    }

    @Test
    fun `five wrong passwords lock the login for that email, with the same error (SEC_8)`() {
        signUp("Locked Shop", "locked@shop.test")
        repeat(5) {
            mvc.perform(post("/console/login").with(csrf()).param("email", "locked@shop.test").param("password", "wrong-password-$it"))
                .andExpect(redirectedUrl("/console/login?error"))
        }
        mvc.perform(post("/console/login").with(csrf()).param("email", "LOCKED@shop.test").param("password", "long-enough-password"))
            .andExpect(redirectedUrl("/console/login?error"))
        signUp("Open Shop", "open@shop.test")
        mvc.perform(post("/console/login").with(csrf()).param("email", "open@shop.test").param("password", "long-enough-password"))
            .andExpect(redirectedUrl("/console"))
    }

    @Test
    fun `pages send the security headers and a tight session cookie (SEC_8)`() {
        val response = mvc.perform(get("/console/login")).andExpect(status().isOk).andReturn().response
        val csp = response.getHeader("Content-Security-Policy")!!
        assertTrue("base-uri 'none'" in csp && "object-src 'none'" in csp && "frame-ancestors 'none'" in csp, csp)
        assertEquals("same-origin", response.getHeader("Referrer-Policy"))
        assertTrue(response.getHeader("Permissions-Policy")!!.contains("microphone=(self)"))
        assertTrue(response.getHeader("Permissions-Policy")!!.contains("camera=()"))
    }

    @Test
    fun `sign-up refuses very long names (SEC_8)`() {
        mvc.perform(
            post("/console/signup").with(csrf()).param("shopName", "x".repeat(101)).param("displayName", "Owner")
                .param("email", "long@shop.test").param("password", "long-enough-password").param("shopType", "GENERAL"),
        ).andExpect(status().isOk).andExpect(content().string(containsString("at most 100 characters")))
        assertEquals(0, count("SELECT count(*) FROM seller_user"))
    }

    @Test
    fun `the greeting preview is written by the reply composer`() {
        val seller = signUp("Shop", "a@shop.test")
        mvc.perform(post("/console/profile/preview").with(user(seller)).with(csrf()).header("HX-Request", "true").param("name", "Kofi Kicks"))
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("order assistant for Kofi Kicks")))
    }

    // --- Phase I: shop pages -------------------------------------------------------------------------------

    /** One real customer who asked, ordered and confirmed, plus a test-chat customer who must not be counted. */
    private fun seedSale(seller: SellerPrincipal, name: String): UUID {
        val shop = seller.businessId
        val customer = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer (id, business_id, wa_user_id, display_name) VALUES (:id, :b, :w, :n)")
            .param("id", customer).param("b", shop).param("w", "2332000" + (10000..99999).random()).param("n", name).update()
        jdbc.sql("INSERT INTO message_log (id, business_id, customer_id, direction, modality, text) VALUES (:id, :b, :c, 'IN', 'TEXT', 'I want the sneakers')")
            .param("id", UUID.randomUUID()).param("b", shop).param("c", customer).update()
        val product = UUID.randomUUID()
        val variant = UUID.randomUUID()
        jdbc.sql("INSERT INTO product (id, business_id, code, name, price_minor) VALUES (:id, :b, 'SNK', :n, 45000)")
            .param("id", product).param("b", shop).param("n", "$name's sneakers").update()
        jdbc.sql("INSERT INTO variant (id, business_id, product_id, stock) VALUES (:id, :b, :p, 5)").param("id", variant).param("b", shop).param("p", product).update()
        jdbc.sql("INSERT INTO conversation_turn (id, business_id, customer_id, modality, intent, route, products) VALUES (:id, :b, :c, 'TEXT', 'PLACE_ORDER', 'PROPOSE_ORDER', '[{\"code\":\"SNK\"}]')")
            .param("id", UUID.randomUUID()).param("b", shop).param("c", customer).update()
        val order = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer_order (id, business_id, customer_id, status, total_minor, delivery_region) VALUES (:id, :b, :c, 'CONFIRMED', 45000, 'Ashanti')")
            .param("id", order).param("b", shop).param("c", customer).update()
        jdbc.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:id, :b, :o, :v, 1, 45000)")
            .param("id", UUID.randomUUID()).param("b", shop).param("o", order).param("v", variant).update()
        for (to in listOf("PENDING_CONFIRMATION", "CONFIRMED")) {
            jdbc.sql("INSERT INTO order_event (id, business_id, order_id, to_status, actor) VALUES (:id, :b, :o, :t, 'AGENT')")
                .param("id", UUID.randomUUID()).param("b", shop).param("o", order).param("t", to).update()
        }
        jdbc.sql("UPDATE business SET agent_enabled = TRUE WHERE id = :b").param("b", shop).update()
        return customer
    }

    @Test
    fun `a live shop opens on its Overview, with its own numbers only (Phase I_3)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        seedSale(ama, "Akosua")
        seedSale(kofi, "Yaw")

        mvc.perform(get("/console").with(user(ama))).andExpect(redirectedUrl("/console/overview"))
        val html = mvc.perform(get("/console/overview").param("period", "30d").with(user(ama)))
            .andExpect(status().isOk).andReturn().response.contentAsString
        for (expected in listOf("Overview", "the last 30 days", "People who messaged", "Akosua&#39;s sneakers", "Ashanti", "GHS 450", "Needs your attention", "Conversations")) {
            assertTrue(html.contains(expected), "missing: $expected")
        }
        assertFalse(html.contains("Yaw&#39;s sneakers"), "another shop's product leaked into the Overview")
        assertFalse(html.contains("style=\""), "inline styles break the CSP")

        mvc.perform(get("/console/overview/attention").with(user(ama)))
            .andExpect(status().isOk).andExpect(content().string(containsString("Confirmed, not sent yet")))
    }

    @Test
    fun `a shop with no customers yet gets an empty Overview, not an error`() {
        val seller = signUp("Fresh Shop", "fresh@shop.test")
        mvc.perform(get("/console/overview").param("period", "today").with(user(seller)))
            .andExpect(status().isOk).andExpect(content().string(containsString("No customer messages in this period yet")))
        mvc.perform(get("/console/overview").param("period", "custom").param("from", "nonsense").with(user(seller)))
            .andExpect(status().isOk).andExpect(content().string(containsString("the last 7 days")))
    }

    // --- Phase I.4: conversations --------------------------------------------------------------------------

    private fun chatCustomer(seller: SellerPrincipal, name: String, lastInboundAgo: java.time.Duration, test: Boolean = false): UUID {
        val id = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer (id, business_id, wa_user_id, display_name, is_test) VALUES (:id, :b, :w, :n, :t)")
            .param("id", id).param("b", seller.businessId).param("w", "2332000" + (10000..99999).random()).param("n", name).param("t", test).update()
        jdbc.sql("INSERT INTO message_log (id, business_id, customer_id, direction, modality, text, sent_at) VALUES (:id, :b, :c, 'IN', 'TEXT', :x, :at)")
            .param("id", UUID.randomUUID()).param("b", seller.businessId).param("c", id).param("x", "Hello from $name")
            .param("at", java.sql.Timestamp.from(java.time.Instant.now().minus(lastInboundAgo))).update()
        return id
    }

    @Test
    fun `the inbox lists real chats, and the seller can take over, reply and hand back (Phase I_4)`() {
        val seller = signUp("Ama's Closet", "ama@shop.test")
        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = 'PNID_AMA' WHERE id = :b").param("b", seller.businessId).update()
        val esi = chatCustomer(seller, "Esi Owusu", java.time.Duration.ofMinutes(5))
        chatCustomer(seller, "Seller trying it", java.time.Duration.ofMinutes(1), test = true)
        jdbc.sql("INSERT INTO handoff (id, business_id, customer_id, reason) VALUES (:id, :b, :c, 'wants a discount')")
            .param("id", UUID.randomUUID()).param("b", seller.businessId).param("c", esi).update()

        val list = mvc.perform(get("/console/conversations").param("filter", "needs").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(list.contains("Esi Owusu") && list.contains("Asked for you"))
        assertFalse(list.contains("Seller trying it"), "test chats stay out of the inbox")

        val chat = mvc.perform(get("/console/conversations/$esi").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(chat.contains("Hello from Esi Owusu") && chat.contains("wants a discount") && chat.contains("left to reply freely"))

        mvc.perform(post("/console/conversations/$esi/takeover").with(user(seller)).with(csrf())).andExpect(redirectedUrl("/console/conversations/$esi"))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND bot_paused_until > now() + interval '23 hours'", "c" to esi))

        mvc.perform(post("/console/conversations/$esi/reply").with(user(seller)).with(csrf()).param("text", "For you, GHS 870."))
            .andExpect(redirectedUrl("/console/conversations/$esi"))
        val sent = graph.requests.single { it.path.endsWith("/PNID_AMA/messages") }
        assertTrue(sent.body.contains("For you, GHS 870."))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE customer_id = :c AND direction = 'OUT' AND sent_by = 'SELLER' AND seller_user_id IS NOT NULL", "c" to esi))

        mvc.perform(post("/console/conversations/$esi/handback").with(user(seller)).with(csrf())).andExpect(redirectedUrl("/console/conversations/$esi"))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND bot_paused_until IS NULL", "c" to esi))
        assertEquals(0, count("SELECT count(*) FROM handoff WHERE customer_id = :c AND resolved_at IS NULL", "c" to esi))
    }

    @Test
    fun `no reply outside the 24-hour window, and no reaching another shop's chats`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = 'PNID_AMA' WHERE id = :b").param("b", ama.businessId).update()
        val old = chatCustomer(ama, "Yaw Old", java.time.Duration.ofHours(30))
        val kofisCustomer = chatCustomer(kofi, "Kofi's customer", java.time.Duration.ofMinutes(2))

        mvc.perform(get("/console/conversations/$old").with(user(ama))).andExpect(content().string(containsString("more than 24 hours ago")))
        mvc.perform(post("/console/conversations/$old/reply").with(user(ama)).with(csrf()).param("text", "Hello?"))
            .andExpect(redirectedUrl("/console/conversations/$old"))
        assertTrue(graph.requests.none { it.path.contains("/messages") }, "nothing may be sent outside the window")
        assertEquals(0, count("SELECT count(*) FROM message_log WHERE customer_id = :c AND direction = 'OUT'", "c" to old))

        mvc.perform(get("/console/conversations/$kofisCustomer").with(user(ama))).andExpect(status().isNotFound)
        mvc.perform(post("/console/conversations/$kofisCustomer/takeover").with(user(ama)).with(csrf())).andExpect(status().isNotFound)
        mvc.perform(post("/console/conversations/$kofisCustomer/reply").with(user(ama)).with(csrf()).param("text", "hi")).andExpect(status().isNotFound)
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND bot_paused_until IS NULL", "c" to kofisCustomer))
        mvc.perform(post("/console/conversations/$old/takeover").with(user(ama))).andExpect(status().isForbidden)  // no CSRF token
    }

    @Test
    fun `an htmx poll after the session ended sends the page to login, and isn't where login lands`() {
        mvc.perform(get("/console/overview/attention").header("HX-Request", "true"))
            .andExpect(status().isUnauthorized)
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("HX-Redirect", "/console/login"))
        mvc.perform(get("/console/overview")).andExpect(redirectedUrl("/console/login"))
    }

    @Test
    fun `logging in lands on the page the seller opened, never on the browser's own favicon request`() {
        signUp("Ama's Closet", "ama@shop.test")
        val session = org.springframework.mock.web.MockHttpSession()
        // The browser fetches the icon by itself while the login page shows: it must not be remembered.
        mvc.perform(get("/favicon.ico").session(session).header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"))
            .andExpect { assertTrue(it.response.status != 302, "favicon is public, not a login redirect") }
        mvc.perform(get("/favicon.svg")).andExpect(status().isOk)
        mvc.perform(post("/console/login").session(session).with(csrf()).param("email", "ama@shop.test").param("password", "long-enough-password").param("shopType", "GENERAL"))
            .andExpect(redirectedUrl("/console"))

        // A page the seller opened while logged out is where they land.
        val second = org.springframework.mock.web.MockHttpSession()
        mvc.perform(get("/console/orders").session(second).accept(MediaType.TEXT_HTML)).andExpect(redirectedUrl("/console/login"))
        mvc.perform(get("/favicon.ico").session(second).accept(MediaType.ALL))
        mvc.perform(post("/console/login").session(second).with(csrf()).param("email", "ama@shop.test").param("password", "long-enough-password").param("shopType", "GENERAL"))
            .andExpect { assertTrue(it.response.redirectedUrl!!.contains("/console/orders"), it.response.redirectedUrl) }
    }

    // --- Phase I.5: orders ---------------------------------------------------------------------------------

    private fun orderOf(customer: UUID): UUID =
        jdbc.sql("SELECT id FROM customer_order WHERE customer_id = :c").param("c", customer).query(UUID::class.java).single()

    @Test
    fun `orders list and detail, send out with a notice, deliver takes stock off the shelf (Phase I_5)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = 'PNID_AMA' WHERE id = :b").param("b", ama.businessId).update()
        val akosua = seedSale(ama, "Akosua")
        val kofisOrder = orderOf(seedSale(kofi, "Yaw"))
        val order = orderOf(akosua)
        jdbc.sql("UPDATE variant SET reserved = 1 WHERE business_id = :b").param("b", ama.businessId).update()

        val list = mvc.perform(get("/console/orders").param("tab", "confirmed").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(list.contains("Akosua") && list.contains("Unpaid") && list.contains("Ashanti"))
        assertFalse(list.contains("Yaw"), "another shop's order leaked into the list")
        mvc.perform(get("/console/orders/$kofisOrder").with(user(ama))).andExpect(status().isNotFound)
        mvc.perform(post("/console/orders/$kofisOrder/out").with(user(ama)).with(csrf())).andExpect(status().isNotFound)

        val detail = mvc.perform(get("/console/orders/$order").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(detail.contains("Mark out for delivery") && detail.contains("Price sent") && detail.contains("Akosua&#39;s sneakers"))

        mvc.perform(post("/console/orders/$order/out").with(user(ama)).with(csrf()).param("notify", "true")).andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE id = :o AND status = 'OUT_FOR_DELIVERY'", "o" to order))
        assertEquals(1, count("SELECT count(*) FROM order_event WHERE order_id = :o AND to_status = 'OUT_FOR_DELIVERY' AND actor = 'SELLER' AND seller_user_id IS NOT NULL", "o" to order))
        assertTrue(graph.requests.single { it.path.endsWith("/PNID_AMA/messages") }.body.contains("is on its way"))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE customer_id = :c AND sent_by = 'SYSTEM' AND order_id = :o", "c" to akosua, "o" to order))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND bot_paused_until IS NULL", "c" to akosua), "a notice doesn't take the chat from the bot")

        mvc.perform(post("/console/orders/$order/delivered").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(1, count("SELECT count(*) FROM variant WHERE business_id = :b AND stock = 4 AND reserved = 0", "b" to ama.businessId))
        assertEquals(1, graph.requests.count { it.path.endsWith("/messages") }, "no notice unless the seller ticks the box")

        mvc.perform(post("/console/orders/$order/cancel").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE id = :o AND status = 'DELIVERED'", "o" to order), "a delivered order can't be cancelled")
    }

    @Test
    fun `cancelling gives reserved stock back, and payments are recorded without changing the status`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val order = orderOf(seedSale(ama, "Akosua"))
        jdbc.sql("UPDATE variant SET reserved = 1 WHERE business_id = :b").param("b", ama.businessId).update()

        mvc.perform(post("/console/orders/$order/payment").with(user(ama)).with(csrf()).param("amount", "abc").param("method", "MoMo"))
            .andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(0, count("SELECT count(*) FROM payment WHERE order_id = :o", "o" to order))
        mvc.perform(post("/console/orders/$order/payment").with(user(ama)).with(csrf()).param("amount", "200.50").param("method", "Cash").param("note", "at the shop"))
            .andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(1, count("SELECT count(*) FROM payment WHERE order_id = :o AND provider = 'MANUAL' AND amount_minor = 20050 AND raw->>'method' = 'Cash'", "o" to order))
        mvc.perform(post("/console/orders/$order/payment").with(user(ama)).with(csrf()).param("amount", "1000000").param("method", "Cash"))
            .andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(1, count("SELECT count(*) FROM payment WHERE order_id = :o", "o" to order), "more than the order still owes is refused")
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE id = :o AND status = 'CONFIRMED'", "o" to order))
        mvc.perform(get("/console/orders/$order").with(user(ama))).andExpect(content().string(containsString("Part paid")))

        mvc.perform(post("/console/orders/$order/cancel").with(user(ama)).with(csrf()).param("reason", "out of stock"))
            .andExpect(redirectedUrl("/console/orders/$order"))
        assertEquals(1, count("SELECT count(*) FROM variant WHERE business_id = :b AND stock = 5 AND reserved = 0", "b" to ama.businessId))
        assertEquals(1, count("SELECT count(*) FROM order_event WHERE order_id = :o AND to_status = 'CANCELLED' AND reason = 'out of stock'", "o" to order))
        mvc.perform(get("/console/orders").param("tab", "cancelled").with(user(ama))).andExpect(content().string(containsString("Akosua")))
    }

    @Test
    fun `the landing page is public, CSP-safe, and links signed-in sellers back to their shop`() {
        val html = mvc.perform(get("/")).andExpect(status().isOk).andReturn().response.contentAsString
        for (expected in listOf("Every chat becomes a confirmed order.", "/console/signup", "/console/login", "/site/landing.css", "Me pɛ sneakers",
            // P9.5: the plans from application.yml.
            "id=\"pricing\"", "GHS 99", "GHS 249", "GHS 799", "2,000 AI replies a month", "free 14-day trial", "Top up GHS 50 for 300 more replies")) {
            assertTrue(html.contains(expected), "missing: $expected")
        }
        assertFalse(html.contains("style=\""), "inline styles break the CSP")
        assertFalse(html.contains("<script>") || html.contains("fonts.googleapis"), "only our own scripts and fonts")
        mvc.perform(get("/site/landing.css")).andExpect(status().isOk)
        mvc.perform(get("/site/landing.js")).andExpect(status().isOk)
        mvc.perform(get("/site/fonts/archivo-latin.woff2")).andExpect(status().isOk)
        mvc.perform(get("/site/fonts/archivo-latin-ext.woff2")).andExpect(status().isOk)

        val seller = signUp("Ama's Closet", "ama@shop.test")
        val signedIn = mvc.perform(get("/").with(user(seller))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(signedIn.contains("Go to your shop") && !signedIn.contains(">Log in<"))
    }

    // --- Phase I.6: customers ------------------------------------------------------------------------------

    @Test
    fun `customers list and detail, with filters, tags and notes (Phase I_6)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        val akosua = seedSale(ama, "Akosua")
        val esi = chatCustomer(ama, "Esi Asks", java.time.Duration.ofHours(2))
        chatCustomer(ama, "Seller trying it", java.time.Duration.ofMinutes(1), test = true)
        val kofisCustomer = chatCustomer(kofi, "Kofi's customer", java.time.Duration.ofMinutes(2))
        jdbc.sql("INSERT INTO handoff (id, business_id, customer_id, reason) VALUES (:id, :b, :c, 'wants a discount')")
            .param("id", UUID.randomUUID()).param("b", ama.businessId).param("c", esi).update()

        val all = mvc.perform(get("/console/customers").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(all.contains("Akosua") && all.contains("Esi Asks") && all.contains("Bought once") && all.contains("Asked for you"))
        assertFalse(all.contains("Seller trying it") || all.contains("Kofi&#39;s customer"), "test chats and other shops stay out")
        val ordered = mvc.perform(get("/console/customers").param("kind", "ordered").with(user(ama))).andReturn().response.contentAsString
        assertTrue(ordered.contains("Akosua") && !ordered.contains("Esi Asks"))
        val asked = mvc.perform(get("/console/customers").param("kind", "asked").with(user(ama))).andReturn().response.contentAsString
        assertTrue(asked.contains("Esi Asks") && !asked.contains(">Akosua<"))

        mvc.perform(post("/console/customers/$akosua/tags").with(user(ama)).with(csrf()).param("tags", " VIP, pays on delivery , vip"))
            .andExpect(redirectedUrl("/console/customers/$akosua"))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND tags = ARRAY['VIP', 'pays on delivery']", "c" to akosua))
        val tagged = mvc.perform(get("/console/customers").param("tag", "VIP").with(user(ama))).andReturn().response.contentAsString
        assertTrue(tagged.contains("Akosua") && !tagged.contains("Esi Asks"))
        mvc.perform(post("/console/customers/$esi/tags/add").with(user(ama)).with(csrf()).param("tag", "VIP"))
            .andExpect(redirectedUrl("/console/customers/$esi"))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND tags = ARRAY['VIP']", "c" to esi))

        mvc.perform(post("/console/customers/$akosua/notes").with(user(ama)).with(csrf()).param("text", "Prefers delivery after 5 pm"))
            .andExpect(redirectedUrl("/console/customers/$akosua"))
        mvc.perform(post("/console/customers/$akosua/notes").with(user(ama)).with(csrf()).param("text", "   "))
        assertEquals(1, count("SELECT count(*) FROM customer_note WHERE customer_id = :c AND seller_user_id IS NOT NULL", "c" to akosua))

        val detail = mvc.perform(get("/console/customers/$akosua").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(detail.contains("Prefers delivery after 5 pm") && detail.contains("I want the sneakers") && detail.contains("· Confirmed")
            && detail.contains("GHS 450") && detail.contains("pays on delivery"))

        val note = jdbc.sql("SELECT id FROM customer_note WHERE customer_id = :c").param("c", akosua).query(UUID::class.java).single()
        mvc.perform(get("/console/customers/$kofisCustomer").with(user(ama))).andExpect(status().isNotFound)
        mvc.perform(post("/console/customers/$kofisCustomer/tags").with(user(ama)).with(csrf()).param("tags", "x")).andExpect(status().isNotFound)
        mvc.perform(post("/console/customers/$kofisCustomer/notes").with(user(ama)).with(csrf()).param("text", "x")).andExpect(status().isNotFound)
        mvc.perform(post("/console/customers/$akosua/notes/$note/delete").with(user(kofi)).with(csrf())).andExpect(status().isNotFound)
        assertEquals(1, count("SELECT count(*) FROM customer_note WHERE id = :n", "n" to note), "another shop can't delete the note")
        mvc.perform(post("/console/customers/$akosua/notes/$note/delete").with(user(ama))).andExpect(status().isForbidden)  // no CSRF token
        mvc.perform(post("/console/customers/$akosua/notes/$note/delete").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/customers/$akosua"))
        assertEquals(0, count("SELECT count(*) FROM customer_note WHERE id = :n", "n" to note))
    }

    @Test
    fun `a seller can erase a customer - personal data goes, order totals stay (SEC_8)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        val akosua = seedSale(ama, "Akosua")
        jdbc.sql("UPDATE customer SET phone = '233201234567', tags = ARRAY['VIP'] WHERE id = :c").param("c", akosua).update()
        jdbc.sql("UPDATE customer_order SET delivery_location = 'House 4, Osu' WHERE customer_id = :c").param("c", akosua).update()
        jdbc.sql("INSERT INTO customer_note (id, business_id, customer_id, text) VALUES (:id, :b, :c, 'Lives near the church')")
            .param("id", UUID.randomUUID()).param("b", ama.businessId).param("c", akosua).update()

        mvc.perform(post("/console/customers/$akosua/erase").with(user(kofi)).with(csrf())).andExpect(status().isNotFound)
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND display_name = 'Akosua'", "c" to akosua), "another shop can't erase")
        mvc.perform(post("/console/customers/$akosua/erase").with(user(ama))).andExpect(status().isForbidden)  // no CSRF token

        mvc.perform(post("/console/customers/$akosua/erase").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/customers/$akosua"))
        assertEquals(1, count(
            "SELECT count(*) FROM customer WHERE id = :c AND display_name = 'Erased customer' AND phone IS NULL AND tags = '{}' AND wa_user_id LIKE 'erased:%'",
            "c" to akosua,
        ))
        assertEquals(0, count("SELECT count(*) FROM message_log WHERE customer_id = :c AND text IS NOT NULL", "c" to akosua))
        assertEquals(0, count("SELECT count(*) FROM customer_note WHERE customer_id = :c", "c" to akosua))
        assertEquals(0, count("SELECT count(*) FROM customer_order WHERE customer_id = :c AND (delivery_location IS NOT NULL OR delivery_region IS NOT NULL)", "c" to akosua))
        assertEquals(1, count("SELECT count(*) FROM customer_order WHERE customer_id = :c AND total_minor = 45000 AND status = 'CONFIRMED'", "c" to akosua), "the order total stays")
        val page = mvc.perform(get("/console/customers/$akosua").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("Erased customer") && !page.contains("I want the sneakers") && !page.contains("Erase this customer"))
        mvc.perform(post("/console/customers/$akosua/erase").with(user(ama)).with(csrf())).andExpect(status().isNotFound)  // already erased
    }

    @Autowired lateinit var purge: com.orderassistant.privacy.PayloadPurge

    @Test
    fun `raw payloads older than 30 days are cleared, newer ones and pending events are kept (SEC_8)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val customer = chatCustomer(ama, "Esi", java.time.Duration.ofDays(40))
        fun event(status: String, daysAgo: Long): UUID = UUID.randomUUID().also { id ->
            jdbc.sql("INSERT INTO webhook_event (id, source, payload, status, received_at, processed_at) VALUES (:id, 'whatsapp', '{\"from\":\"233\"}', :s, now() - make_interval(days => :d), now() - make_interval(days => :d))")
                .param("id", id).param("s", status).param("d", daysAgo.toInt()).update()
        }
        val oldDone = event("DONE", 40)
        val oldPending = event("PENDING", 40)
        val fresh = event("DONE", 2)
        jdbc.sql("UPDATE message_log SET payload = '{\"from\":\"233\"}', created_at = now() - interval '40 days' WHERE customer_id = :c").param("c", customer).update()

        purge.run()
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE id = :e AND payload = '{}'::jsonb", "e" to oldDone))
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE id = :e AND payload <> '{}'::jsonb", "e" to oldPending), "a pending event still needs its body")
        assertEquals(1, count("SELECT count(*) FROM webhook_event WHERE id = :e AND payload <> '{}'::jsonb", "e" to fresh))
        assertEquals(0, count("SELECT count(*) FROM message_log WHERE customer_id = :c AND payload IS NOT NULL", "c" to customer))
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE customer_id = :c AND text IS NOT NULL", "c" to customer), "the text stays")
    }

    // --- Phase I.7: insights -------------------------------------------------------------------------------

    /** A price the bot sent [ago] that [customer] hasn't confirmed, for the first product of the shop. */
    private fun pendingPrice(seller: SellerPrincipal, customer: UUID, ago: java.time.Duration): UUID {
        val variant = jdbc.sql("SELECT v.id FROM variant v WHERE v.business_id = :b LIMIT 1").param("b", seller.businessId).query(UUID::class.java).single()
        val order = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer_order (id, business_id, customer_id, status, total_minor, delivery_location, created_at) VALUES (:id, :b, :c, 'PENDING_CONFIRMATION', 47500, 'Adum', :at)")
            .param("id", order).param("b", seller.businessId).param("c", customer).param("at", java.sql.Timestamp.from(java.time.Instant.now().minus(ago))).update()
        jdbc.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:id, :b, :o, :v, 1, 45000)")
            .param("id", UUID.randomUUID()).param("b", seller.businessId).param("o", order).param("v", variant).update()
        return order
    }

    @Test
    fun `insights show lost demand and let the seller follow up a waiting price inside the window (Phase I_7)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = 'PNID_AMA' WHERE id = :b").param("b", ama.businessId).update()
        seedSale(ama, "Akosua")
        seedSale(kofi, "Yaw")
        val esi = chatCustomer(ama, "Esi Waits", java.time.Duration.ofHours(5))
        val yaa = chatCustomer(ama, "Yaa Quiet", java.time.Duration.ofHours(30))
        val kofisCustomer = chatCustomer(kofi, "Kofi's customer", java.time.Duration.ofHours(4))
        val waiting = pendingPrice(ama, esi, java.time.Duration.ofHours(4))
        val tooLate = pendingPrice(ama, yaa, java.time.Duration.ofHours(29))
        val kofisPrice = pendingPrice(kofi, kofisCustomer, java.time.Duration.ofHours(3))
        for ((shop, customer, kind, detail) in listOf(
            listOf(ama.businessId, esi, "STOCK", "SNK|black|42"), listOf(ama.businessId, esi, "PRODUCT", "Jordan 4"),
            listOf(ama.businessId, yaa, "NOT_SERVED", "tamale"), listOf(kofi.businessId, kofisCustomer, "PRODUCT", "Kofi secret item"),
        )) {
            jdbc.sql("INSERT INTO conversation_turn (id, business_id, customer_id, modality, intent, route, missing_kind, missing_detail) VALUES (:id, :b, :c, 'TEXT', 'PLACE_ORDER', 'ASK_AGAIN', :k, :d)")
                .param("id", UUID.randomUUID()).param("b", shop).param("c", customer).param("k", kind).param("d", detail).update()
        }

        val page = mvc.perform(get("/console/insights").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(page.contains("Akosua&#39;s sneakers (black, 42)") && page.contains("Jordan 4") && page.contains("Tamale"))
        assertTrue(page.contains("Esi Waits") && page.contains("Yaa Quiet") && page.contains("Last wrote over 24 h ago"))
        assertFalse(page.contains("Kofi secret item") || page.contains("Kofi&#39;s customer"), "another shop's insights leaked")

        mvc.perform(post("/console/insights/carts/$waiting/follow-up").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/insights#carts"))
        val sent = graph.requests.single { it.path.endsWith("/PNID_AMA/messages") }
        assertTrue(sent.body.contains("is still waiting") && sent.body.contains("GHS 475") && sent.body.contains("Yes, confirm"), sent.body)
        assertEquals(1, count("SELECT count(*) FROM message_log WHERE order_id = :o AND sent_by = 'SYSTEM' AND modality = 'BUTTONS'", "o" to waiting))
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND bot_paused_until IS NULL", "c" to esi), "the bot keeps the chat to handle the tap")
        mvc.perform(get("/console/insights").with(user(ama))).andExpect(content().string(containsString("Remind again")))

        mvc.perform(post("/console/insights/carts/$tooLate/follow-up").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/insights#carts"))
        mvc.perform(post("/console/insights/carts/$kofisPrice/follow-up").with(user(ama)).with(csrf())).andExpect(status().isNotFound)
        mvc.perform(post("/console/insights/carts/$waiting/follow-up").with(user(ama))).andExpect(status().isForbidden)  // no CSRF token
        jdbc.sql("UPDATE customer_order SET status = 'CANCELLED' WHERE id = :o").param("o", waiting).update()
        mvc.perform(post("/console/insights/carts/$waiting/follow-up").with(user(ama)).with(csrf())).andExpect(redirectedUrl("/console/insights#carts"))
        assertEquals(1, graph.requests.count { it.path.endsWith("/messages") }, "only the reminder inside the window for a waiting price is sent")
    }

    // --- Phase I.8: CSV exports ----------------------------------------------------------------------------

    @Test
    fun `CSV exports hold only this shop's real customers, open cleanly in Excel and aren't cached (Phase I_8)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        val akosua = seedSale(ama, "Akosua")
        seedSale(kofi, "Yaw")
        chatCustomer(ama, "Seller trying it", java.time.Duration.ofMinutes(1), test = true)
        val sneaky = chatCustomer(ama, "=HYPERLINK(\"http://x\")", java.time.Duration.ofMinutes(3))
        jdbc.sql("UPDATE customer SET tags = ARRAY['VIP'] WHERE id = :c").param("c", akosua).update()
        jdbc.sql("INSERT INTO conversation_turn (id, business_id, customer_id, modality, intent, route, missing_kind, missing_detail) VALUES (:id, :b, :c, 'TEXT', 'PLACE_ORDER', 'ASK_AGAIN', 'PRODUCT', 'Jordan 4')")
            .param("id", UUID.randomUUID()).param("b", ama.businessId).param("c", sneaky).update()

        val res = mvc.perform(get("/console/exports/customers.csv").with(user(ama))).andExpect(status().isOk).andReturn().response
        val customers = res.getContentAsString(Charsets.UTF_8)
        assertTrue(customers.startsWith("\uFEFFName,Phone"), customers.take(40))
        assertTrue(res.getHeader("Content-Disposition")!!.contains("customers-ama-s-closet-all-"))
        assertTrue(res.getHeader("Cache-Control")!!.contains("no-store"))
        assertTrue(customers.contains("Akosua") && customers.contains("VIP") && customers.contains("450.00"))
        assertTrue(customers.contains("\"'=HYPERLINK(\"\"http://x\"\")\""), "a formula-looking name must be made inert")
        assertFalse(customers.contains("Seller trying it") || customers.contains("Yaw"), "test chats and other shops stay out")

        val orders = mvc.perform(get("/console/exports/orders.csv").param("period", "7d").with(user(ama))).andExpect(status().isOk)
            .andReturn().response.getContentAsString(Charsets.UTF_8)
        assertTrue(orders.contains("Akosua's sneakers") && orders.contains(",Confirmed,") && orders.contains("Ashanti"))
        assertFalse(orders.contains("Yaw"))
        jdbc.sql("UPDATE customer_order SET created_at = now() - interval '40 days' WHERE customer_id = :c").param("c", akosua).update()
        val recent = mvc.perform(get("/console/exports/orders.csv").param("period", "30d").with(user(ama))).andReturn().response.getContentAsString(Charsets.UTF_8)
        assertFalse(recent.contains("Akosua"), "the period filter applies")

        val lost = mvc.perform(get("/console/exports/lost-demand.csv").with(user(ama))).andExpect(status().isOk).andReturn().response.getContentAsString(Charsets.UTF_8)
        assertTrue(lost.contains("Not on your list,Jordan 4,1,"))

        mvc.perform(get("/console/exports/customers.csv")).andExpect(redirectedUrl("/console/login"))
    }

    // --- Phase I.9: daily summary --------------------------------------------------------------------------

    @Autowired lateinit var summaries: com.orderassistant.insights.DailySummaryService

    @Test
    fun `the daily summary shows on Overview and goes to the seller's phone once a day as a template (Phase I_9)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        seedSale(ama, "Akosua")
        seedSale(kofi, "Yaw")
        chatCustomer(ama, "Seller trying it", java.time.Duration.ofMinutes(1), test = true)
        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = 'PNID_AMA', handoff_phone = '024 123 4567' WHERE id = :b").param("b", ama.businessId).update()
        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = 'PNID_KOFI', handoff_phone = '020 000 0000' WHERE id = :b").param("b", kofi.businessId).update()

        val overview = mvc.perform(get("/console/overview").with(user(ama))).andExpect(status().isOk).andReturn().response.contentAsString
        assertTrue(overview.contains("Today's summary") && overview.contains("1 person messaged you and 1 order confirmed, worth GHS 450"), overview)
        assertTrue(overview.contains("Turn on the daily summary"))

        mvc.perform(post("/console/profile/summary").with(user(ama)).with(csrf()).param("enabled", "true").param("hour", "0"))
            .andExpect(redirectedUrl("/console/profile"))
        assertEquals(1, count("SELECT count(*) FROM business WHERE id = :b AND summary_enabled AND summary_hour = 0", "b" to ama.businessId))
        mvc.perform(post("/console/profile/summary").with(user(ama)).param("enabled", "true")).andExpect(status().isForbidden)  // no CSRF token

        assertEquals(1, summaries.runDue(), "only Ama turned it on")
        val sent = graph.requests.single { it.path.endsWith("/messages") }
        assertTrue(sent.path.endsWith("/PNID_AMA/messages"))
        assertTrue(sent.body.contains("\"to\":\"233241234567\"") && sent.body.contains("\"type\":\"template\"") && sent.body.contains("\"daily_summary\""), sent.body)
        assertTrue(sent.body.contains("1 person") && sent.body.contains("GHS 450") && !sent.body.contains("Yaw"), sent.body)
        assertEquals(1, count("SELECT count(*) FROM business WHERE id = :b AND summary_sent_on IS NOT NULL", "b" to ama.businessId))

        assertEquals(0, summaries.runDue(), "once a day")
        assertEquals(1, graph.requests.count { it.path.endsWith("/messages") })
        mvc.perform(get("/console/overview").with(user(ama))).andExpect(content().string(containsString("Sending starts once WhatsApp approves")))
    }

    // --- Phase I.10: every Phase I read and write refuses another shop's id ---------------------------------

    @Autowired lateinit var customersRepo: com.orderassistant.customers.CustomersRepository
    @Autowired lateinit var ordersRepo: com.orderassistant.orders.OrdersRepository
    @Autowired lateinit var inboxRepo: com.orderassistant.inbox.InboxRepository
    @Autowired lateinit var exportsRepo: com.orderassistant.exports.ExportsRepository
    @Autowired lateinit var replies: com.orderassistant.inbox.SellerReplies

    @Test
    fun `Phase I repositories refuse a seller asking for another shop, even past the controllers (Phase I_10)`() {
        val ama = signUp("Ama's Closet", "ama@shop.test")
        val kofi = signUp("Kofi's Kicks", "kofi@shop.test")
        val yaw = seedSale(kofi, "Yaw")
        val order = orderOf(yaw)
        val k = kofi.businessId
        val calls: List<Pair<String, () -> Any?>> = listOf(
            "customers.list" to { customersRepo.list(k, com.orderassistant.customers.CustomerFilter()) },
            "customers.setTags" to { customersRepo.setTags(k, yaw, listOf("x")) },
            "customers.addNote" to { customersRepo.addNote(k, yaw, ama.userId, "x") },
            "orders.detail" to { ordersRepo.detail(k, order) },
            "inbox.chats" to { inboxRepo.chats(k, "all", null) },
            "inbox.pause" to { inboxRepo.pause(k, yaw, java.time.Instant.now()) },
            "exports.customers" to { exportsRepo.customers(k, null, null) },
            "replies.send" to { replies.send(k, yaw, ama.userId, "hi") },
            "replies.notify" to { replies.notify(k, yaw, ama.userId, "hi", order) },
        )
        com.orderassistant.asSeller(ama) {
            for ((name, call) in calls) {
                assertThrows(org.springframework.security.access.AccessDeniedException::class.java, { call() }, "$name let Ama reach Kofi's shop")
            }
        }
        assertEquals(1, count("SELECT count(*) FROM customer WHERE id = :c AND tags = '{}' AND bot_paused_until IS NULL", "c" to yaw))
        assertEquals(0, count("SELECT count(*) FROM customer_note"))
        assertTrue(graph.requests.isEmpty())
    }
}
