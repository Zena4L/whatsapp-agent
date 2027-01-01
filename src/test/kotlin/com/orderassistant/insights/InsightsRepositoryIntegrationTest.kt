package com.orderassistant.insights

import com.embabel.common.ai.model.ModelProvider
import org.springframework.test.context.bean.override.mockito.MockitoBean
import com.orderassistant.asSeller
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.ownerJdbc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.authorization.AuthorizationDeniedException
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * Phase I.2: the insight queries on a small, known shop. Shop A has four real customers and a test customer
 * (left out of everything); shop B exists only to prove nothing of it leaks in.
 */
@SpringBootTest
@Testcontainers
class InsightsRepositoryIntegrationTest {

    // No Ollama in CI: Embabel refuses to start without a model, and these tests never call one.
    @MockitoBean
    lateinit var modelProvider: ModelProvider

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))

        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("app.webhooks.poll-interval") { "1h" }
        }

        val A: UUID = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a")
        val B: UUID = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000b")
    }

    @Autowired lateinit var insights: InsightsRepository

    private val owner: JdbcClient by lazy { ownerJdbc(postgres) }
    private val accra = ZoneId.of("Africa/Accra")
    private val now = Instant.now()
    private val week get() = Period.of("7d", null, null, accra)

    private fun seller(shop: UUID) = SellerPrincipal(UUID.randomUUID(), shop, "s@shop.test", "Seller", null)

    private fun ago(minutes: Long) = Timestamp.from(now.minus(Duration.ofMinutes(minutes)))
    private fun daysAgo(days: Long) = Timestamp.from(now.minus(Duration.ofDays(days)))

    private fun customer(shop: UUID, name: String, test: Boolean = false): UUID = UUID.randomUUID().also {
        owner.sql("INSERT INTO customer (id, business_id, wa_user_id, display_name, is_test) VALUES (:id, :b, :w, :n, :t)")
            .param("id", it).param("b", shop).param("w", "2332000${name.hashCode() and 0xffff}").param("n", name).param("t", test).update()
    }

    private fun message(shop: UUID, customer: UUID, direction: String, at: Timestamp, modality: String = "TEXT") {
        owner.sql("INSERT INTO message_log (id, business_id, customer_id, direction, modality, text, sent_at, sent_by) VALUES (:id, :b, :c, :d, :m, 'x', :at, :by)")
            .param("id", UUID.randomUUID()).param("b", shop).param("c", customer).param("d", direction).param("m", modality)
            .param("at", at).param("by", if (direction == "OUT") "AGENT" else null).update()
    }

    private fun turn(customer: UUID, intent: String?, route: String, at: Timestamp, products: String = "[]", missing: Pair<String, String>? = null) {
        owner.sql(
            """
            INSERT INTO conversation_turn (id, business_id, customer_id, modality, intent, route, products, missing_kind, missing_detail, created_at)
            VALUES (:id, :b, :c, 'TEXT', :i, :r, CAST(:p AS jsonb), :mk, :md, :at)
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", A).param("c", customer).param("i", intent).param("r", route).param("p", products)
            .param("mk", missing?.first).param("md", missing?.second).param("at", at).update()
    }

    private fun order(customer: UUID, status: String, total: Long, at: Timestamp, events: List<Pair<String, Timestamp>>, variant: UUID? = null): UUID =
        UUID.randomUUID().also { id ->
            owner.sql(
                """
                INSERT INTO customer_order (id, business_id, customer_id, status, total_minor, delivery_region, delivery_by_bus, created_at, updated_at)
                VALUES (:id, :b, :c, :s, :t, 'Greater Accra', FALSE, :at, :at)
                """.trimIndent(),
            ).param("id", id).param("b", A).param("c", customer).param("s", status).param("t", total).param("at", at).update()
            if (variant != null) {
                owner.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:id, :b, :o, :v, 1, :p)")
                    .param("id", UUID.randomUUID()).param("b", A).param("o", id).param("v", variant).param("p", total).update()
            }
            for ((to, eventAt) in events) {
                owner.sql("INSERT INTO order_event (id, business_id, order_id, to_status, actor, created_at) VALUES (:id, :b, :o, :to, 'AGENT', :at)")
                    .param("id", UUID.randomUUID()).param("b", A).param("o", id).param("to", to).param("at", eventAt).update()
            }
        }

    @BeforeEach
    fun seed() {
        owner.sql(
            "TRUNCATE conversation_turn, order_event, customer_note, handoff, conversation_state, audio_asset, message_log, webhook_event, order_item, payment, customer_order, variant, product, delivery_zone, customer, whatsapp_account, seller_user, business CASCADE",
        ).update()
        for ((shop, n) in listOf(A to 1, B to 2)) {
            owner.sql("INSERT INTO business (id, name, whatsapp_phone_number_id) VALUES (:b, :n, :p)")
                .param("b", shop).param("n", "Shop $n").param("p", "PNID$n").update()
        }
        val product = UUID.randomUUID()
        val variant = UUID.randomUUID()
        owner.sql("INSERT INTO product (id, business_id, code, name, price_minor) VALUES (:id, :b, 'SNK', 'Sneaker', 50000)")
            .param("id", product).param("b", A).update()
        owner.sql("INSERT INTO variant (id, business_id, product_id, option_values, stock) VALUES (:id, :b, :p, '{black,42}', 3)")
            .param("id", variant).param("b", A).param("p", product).update()

        // Ama: new, ordered and confirmed today; the bot answered in 5 s.
        val ama = customer(A, "Ama")
        message(A, ama, "IN", ago(30))
        message(A, ama, "OUT", Timestamp.from(ago(30).toInstant().plusSeconds(5)))
        message(A, ama, "IN", ago(20), "VOICE_NOTE")
        turn(ama, "PLACE_ORDER", "PROPOSE_ORDER", ago(30), """[{"code":"SNK","colour":"black","qty":1}]""")
        order(ama, "CONFIRMED", 50000, ago(30), listOf("PENDING_CONFIRMATION" to ago(30), "CONFIRMED" to ago(25)), variant)

        // Kofi: a returning customer (ordered 20 days ago); confirmed today but the seller cancelled it.
        val kofi = customer(A, "Kofi")
        message(A, kofi, "IN", daysAgo(20))
        order(kofi, "DELIVERED", 30000, daysAgo(20), listOf("PENDING_CONFIRMATION" to daysAgo(20), "CONFIRMED" to daysAgo(20)))
        message(A, kofi, "IN", ago(40))
        turn(kofi, "ASK_QUESTION", "ANSWER_QUESTION", ago(40))
        order(kofi, "CANCELLED", 40000, ago(39), listOf("PENDING_CONFIRMATION" to ago(39), "CONFIRMED" to ago(38)), variant)

        // Esi: asked, wanted a sold-out size, got a price 3 hours ago and went quiet; asked for a person.
        val esi = customer(A, "Esi")
        message(A, esi, "IN", ago(200))
        turn(esi, "ASK_QUESTION", "ANSWER_QUESTION", ago(200))
        turn(esi, "PLACE_ORDER", "CLARIFY", ago(195), """[{"code":"SNK","colour":"black","size":"42","qty":1}]""", "STOCK" to "SNK|black|42")
        order(esi, "PENDING_CONFIRMATION", 50000, ago(190), listOf("PENDING_CONFIRMATION" to ago(190)), variant)
        owner.sql("INSERT INTO handoff (id, business_id, customer_id, reason, created_at) VALUES (:id, :b, :c, 'wants a discount', :at)")
            .param("id", UUID.randomUUID()).param("b", A).param("c", esi).param("at", ago(100)).update()

        // Yaw: only said hello.
        val yaw = customer(A, "Yaw")
        message(A, yaw, "IN", ago(10))
        turn(yaw, "OTHER", "GREET", ago(10))

        // The seller's own test chat: never counted.
        val test = customer(A, "Test", test = true)
        message(A, test, "IN", ago(15))
        turn(test, "PLACE_ORDER", "CLARIFY", ago(15), """[{"code":"SNK"}]""", "STOCK" to "SNK|black|42")
        order(test, "CONFIRMED", 99000, ago(15), listOf("CONFIRMED" to ago(15)), variant)

        // Shop B.
        message(B, customer(B, "Other shop customer"), "IN", ago(5))
    }

    @Test
    fun `headline numbers follow the metric definitions`() {
        val k = asSeller(seller(A)) { insights.kpis(A, week) }
        assertEquals(4, k.contacted)
        assertEquals(3, k.newContacted)
        assertEquals(1, k.returning)
        assertEquals(2, k.confirmedOrders, "a confirmed order the seller cancelled still counts as confirmed")
        assertEquals(1, k.keptOrders)
        assertEquals(50000, k.revenueMinor, "cancelled orders bring no revenue")
        assertEquals(2, k.confirmedCustomers)
        assertEquals(1, k.repeatCustomers)
        assertEquals(50.0, k.conversionPercent, 1e-9)
        assertEquals(1, k.handoffs)
        assertEquals(5.0, k.replyMedianSeconds!!, 0.5)
    }

    @Test
    fun `the previous period sees only Kofi's old order`() {
        val k = asSeller(seller(A)) { insights.kpis(A, Period.of("custom", week.from.minusDays(20).toString(), week.from.minusDays(14).toString(), accra)) }
        assertEquals(1, k.contacted)
        assertEquals(1, k.confirmedOrders)
        assertEquals(30000, k.revenueMinor)
    }

    @Test
    fun `the funnel always narrows`() {
        val f = asSeller(seller(A)) { insights.funnel(A, week) }
        assertEquals(Funnel(contacted = 4, interested = 3, started = 3, priced = 3, confirmed = 2), f)
    }

    @Test
    fun `daily series, intents, channels and busy hours`() {
        asSeller(seller(A)) {
            val days = insights.daily(A, week)
            assertEquals(7, days.size)
            assertEquals(2, days.sumOf { it.orders })
            assertTrue(days.sumOf { it.people } in 4L..8L)   // a customer can count on two days near midnight
            assertEquals(mapOf("PLACE_ORDER" to 2L, "ASK_QUESTION" to 2L, "OTHER" to 1L), insights.intents(A, week))
            assertEquals(mapOf("TEXT" to 4L, "VOICE_NOTE" to 1L), insights.modalities(A, week))
            val grid = insights.busyHours(A, week)
            assertEquals(7, grid.size)
            assertEquals(12, grid[0].size)
            assertEquals(5, grid.flatten().sum())
        }
    }

    @Test
    fun `products asked about next to products ordered, and regions`() {
        asSeller(seller(A)) {
            assertEquals(listOf(ProductStat("SNK", "Sneaker", askedBy = 2, orderedQty = 1, revenueMinor = 50000)), insights.topProducts(A, week))
            assertEquals(listOf(RegionStat("Greater Accra", false, 1)), insights.regions(A, week))
        }
    }

    @Test
    fun `needs attention, lost demand and stale carts`() {
        asSeller(seller(A)) {
            val a = insights.attention(A, Duration.ofHours(2), now)
            assertEquals(1, a.openHandoffs)
            assertEquals("Esi", a.latestHandoffCustomer)
            assertEquals("wants a discount", a.latestHandoffReason)
            assertEquals(1, a.stalePrices)
            assertEquals(50000, a.stalePricesMinor)
            assertEquals(1, a.toSend)
            assertEquals(1, a.soldOutAskers)
            assertEquals("SNK|black|42", a.topSoldOut)
            assertEquals(0, a.pausedChats)

            val lost = insights.lostDemand(A, week, "STOCK")
            assertEquals(listOf("SNK|black|42"), lost.map { it.detail }, "the customer's own spelling is kept")
            assertEquals(1, lost.single().people)
            assertEquals(listOf(CountRow("wants a discount", 1)), insights.handoffReasons(A, week))

            val carts = insights.staleCarts(A, Duration.ofHours(2), now)
            assertEquals(1, carts.size)
            assertEquals("Esi", carts.single().customer)
            assertEquals("1 × Sneaker black 42", carts.single().items)
        }
    }

    @Test
    fun `a seller can't read another shop's insights, and sees only their own`() {
        asSeller(seller(B)) {
            assertThrows<AuthorizationDeniedException> { insights.kpis(A, week) }
            assertThrows<AuthorizationDeniedException> { insights.attention(A, Duration.ofHours(2)) }
            val k = insights.kpis(B, week)
            assertEquals(1, k.contacted)
            assertEquals(0, k.confirmedOrders)
            assertEquals(emptyList<ProductStat>(), insights.topProducts(B, week))
        }
    }
}
