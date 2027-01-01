package com.orderassistant.security

import com.embabel.common.ai.model.ModelProvider
import org.springframework.test.context.bean.override.mockito.MockitoBean
import com.orderassistant.asSeller
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.console.ShopAdminRepository
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.ownerJdbc
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.authorization.AuthorizationDeniedException
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID

/**
 * Phase SEC.7: tenant isolation is enforced by Postgres (V5) and by permission checks, not only by our WHERE clauses.
 * Every query here goes through the app's own pooled connection (role oa_app), with a pool of ONE connection so
 * each test also proves that one shop's setting never stays on the connection for the next.
 */
@SpringBootTest
@Testcontainers
class TenantIsolationIntegrationTest {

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
            registry.add("spring.datasource.hikari.maximum-pool-size") { "1" }
            registry.add("app.webhooks.poll-interval") { "1h" }
        }

        val A: UUID = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001")
        val B: UUID = UUID.fromString("bbbbbbbb-0000-0000-0000-000000000002")
    }

    @Autowired lateinit var app: JdbcClient
    @Autowired lateinit var transactions: TenantTransactionManager
    @Autowired lateinit var platform: PlatformDb
    @Autowired lateinit var shops: ShopRepository
    @Autowired lateinit var businesses: BusinessRepository
    @Autowired lateinit var admin: ShopAdminRepository
    @Autowired lateinit var orders: OrderService

    private val owner: JdbcClient by lazy { ownerJdbc(postgres) }
    private val tx by lazy { TransactionTemplate(transactions) }
    private val orderOf = mutableMapOf<UUID, UUID>()
    private val customerOf = mutableMapOf<UUID, UUID>()

    @BeforeEach
    fun seedTwoShops() {
        owner.sql(
            "TRUNCATE handoff, conversation_state, audio_asset, message_log, webhook_event, order_item, payment, customer_order, variant, product, delivery_zone, customer, whatsapp_account, seller_user, business CASCADE",
        ).update()
        for ((shop, n) in listOf(A to 1, B to 2)) {
            val product = UUID.randomUUID()
            val variant = UUID.randomUUID()
            val customer = UUID.randomUUID().also { customerOf[shop] = it }
            val order = UUID.randomUUID().also { orderOf[shop] = it }
            owner.sql("INSERT INTO business (id, name, whatsapp_phone_number_id, agent_enabled) VALUES (:b, :n, :p, TRUE)")
                .param("b", shop).param("n", "Shop $n").param("p", "PNID$n").update()
            owner.sql("INSERT INTO product (id, business_id, code, name, price_minor) VALUES (:id, :b, 'P', :n, 1000)")
                .param("id", product).param("b", shop).param("n", "Product of shop $n").update()
            owner.sql("INSERT INTO variant (id, business_id, product_id, stock) VALUES (:id, :b, :p, 5)")
                .param("id", variant).param("b", shop).param("p", product).update()
            owner.sql("INSERT INTO delivery_zone (id, business_id, name, fee_minor) VALUES (:id, :b, 'Osu', 2000)")
                .param("id", UUID.randomUUID()).param("b", shop).update()
            owner.sql("INSERT INTO customer (id, business_id, wa_user_id) VALUES (:id, :b, '2332000')")
                .param("id", customer).param("b", shop).update()
            owner.sql("INSERT INTO customer_order (id, business_id, customer_id, status, total_minor) VALUES (:id, :b, :c, 'PENDING_CONFIRMATION', 1000)")
                .param("id", order).param("b", shop).param("c", customer).update()
            owner.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:id, :b, :o, :v, 1, 1000)")
                .param("id", UUID.randomUUID()).param("b", shop).param("o", order).param("v", variant).update()
            val message = UUID.randomUUID()
            owner.sql("INSERT INTO message_log (id, business_id, customer_id, direction, wa_message_id, modality, text) VALUES (:id, :b, :c, 'IN', :w, 'TEXT', 'hi')")
                .param("id", message).param("b", shop).param("c", customer).param("w", "wamid.$n").update()
            // P9.5a: usage and payment claims are shop rows too.
            owner.sql("INSERT INTO usage_event (id, business_id, message_log_id, kind) VALUES (:id, :b, :m, 'REPLY')")
                .param("id", UUID.randomUUID()).param("b", shop).param("m", message).update()
            owner.sql("INSERT INTO billing_payment (id, business_id, kind, plan, amount_minor, momo_ref) VALUES (:id, :b, 'PLAN', 'STARTER', 9900, :r)")
                .param("id", UUID.randomUUID()).param("b", shop).param("r", "REF$n").update()
            // P9.5f: periods, billing history and the one-trial-per-number hash.
            owner.sql("INSERT INTO subscription_period (id, business_id, plan, starts_at, ends_at, replies) VALUES (:id, :b, 'TRIAL', now(), now() + INTERVAL '14 days', 100)")
                .param("id", UUID.randomUUID()).param("b", shop).update()
            owner.sql("INSERT INTO billing_event (id, business_id, kind, actor) VALUES (:id, :b, 'TRIAL_STARTED', 'signup')")
                .param("id", UUID.randomUUID()).param("b", shop).update()
            owner.sql("INSERT INTO trial_number (number_hash, business_id) VALUES (:h, :b)").param("h", "hash$n").param("b", shop).update()
            owner.sql("INSERT INTO seller_user (id, business_id, email, display_name, password_hash) VALUES (:id, :b, :e, 'Owner', 'x')")
                .param("id", UUID.randomUUID()).param("b", shop).param("e", "owner$n@shop.test").update()
            owner.sql("INSERT INTO whatsapp_account (business_id, phone_number_id, access_token_enc, connected_via) VALUES (:b, :p, 'secret', 'MANUAL')")
                .param("b", shop).param("p", "PNID$n").update()
        }
        owner.sql("INSERT INTO webhook_event (id, source, payload) VALUES (:id, 'whatsapp', '{}')").param("id", UUID.randomUUID()).update()
    }

    private fun shopTables(): List<String> =
        owner.sql("SELECT table_name FROM information_schema.columns WHERE table_schema = 'public' AND column_name = 'business_id' ORDER BY 1")
            .query(String::class.java).list().filterNotNull()

    private fun <T> asShop(shop: UUID, block: () -> T): T = TenantContext.asSystem(shop) { tx.execute { block() }!! }

    private fun count(sql: String, vararg params: Pair<String, Any>): Long =
        app.sql(sql).apply { params.forEach { (k, v) -> param(k, v) } }.query(Long::class.java).single()

    private fun seller(shop: UUID) = SellerPrincipal(UUID.randomUUID(), shop, "s@shop.test", "Seller", null)

    @Test
    fun `every table with a business_id has forced row-level security and both policies`() {
        val tables = shopTables() + "business"
        assertTrue(tables.size >= 14, tables.toString())
        for (t in tables) {
            val (enabled, forced) = owner.sql("SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname = :t AND relnamespace = 'public'::regnamespace")
                .param("t", t).query { rs, _ -> rs.getBoolean(1) to rs.getBoolean(2) }.single()
            assertTrue(enabled && forced, "$t must have RLS enabled and forced")
            val policies = owner.sql("SELECT policyname FROM pg_policies WHERE tablename = :t ORDER BY 1").param("t", t).query(String::class.java).list()
            assertEquals(listOf("platform_access", "tenant_isolation"), policies, t)
        }
    }

    @Test
    fun `as shop A the database shows only shop A's rows, in every shop table`() {
        asShop(A) {
            for (t in shopTables()) {
                assertEquals(0, count("SELECT count(*) FROM $t WHERE business_id = :b", "b" to B), "$t leaks shop B")
                assertEquals(count("SELECT count(*) FROM $t"), count("SELECT count(*) FROM $t WHERE business_id = :b", "b" to A), t)
            }
            assertEquals(listOf(A), app.sql("SELECT id FROM business").query(UUID::class.java).list())
        }
        // Same single pooled connection, now as B: A's setting is gone.
        asShop(B) {
            assertEquals(listOf("Product of shop 2"), app.sql("SELECT name FROM product").query(String::class.java).list())
        }
    }

    @Test
    fun `shop A can't write shop B's rows`() {
        assertThrows<DataAccessException> {
            asShop(A) {
                app.sql("INSERT INTO delivery_zone (id, business_id, name, fee_minor) VALUES (:id, :b, 'Madina', 1)")
                    .param("id", UUID.randomUUID()).param("b", B).update()
            }
        }
        asShop(A) {
            assertEquals(0, app.sql("UPDATE product SET price_minor = 1 WHERE business_id = :b").param("b", B).update())
            assertEquals(0, app.sql("DELETE FROM variant WHERE business_id = :b").param("b", B).update())
        }
        assertEquals(1000, owner.sql("SELECT price_minor FROM product WHERE business_id = :b").param("b", B).query(Long::class.java).single())
        assertEquals(1, owner.sql("SELECT count(*) FROM variant WHERE business_id = :b").param("b", B).query(Long::class.java).single())
    }

    @Test
    fun `a row can't point at another shop's rows, even for the owner or platform work (SEC_8)`() {
        val bVariant = owner.sql("SELECT id FROM variant WHERE business_id = :b").param("b", B).query(UUID::class.java).single()
        assertThrows<DataAccessException> {
            owner.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:id, :a, :o, :v, 1, 1)")
                .param("id", UUID.randomUUID()).param("a", A).param("o", orderOf.getValue(A)).param("v", bVariant).update()
        }
        assertThrows<DataAccessException> {
            platform.run {
                app.sql("INSERT INTO customer_order (id, business_id, customer_id, status) VALUES (:id, :a, :c, 'PENDING_CONFIRMATION')")
                    .param("id", UUID.randomUUID()).param("a", A).param("c", customerOf.getValue(B)).update()
            }
        }
    }

    @Test
    fun `shop work can add a payment claim but never confirm one (P9_5a)`() {
        assertThrows<DataAccessException> { asShop(A) { app.sql("UPDATE billing_payment SET status = 'CONFIRMED'").update() } }
        assertThrows<DataAccessException> { asShop(A) { app.sql("DELETE FROM billing_payment").update() } }
        assertEquals(0, owner.sql("SELECT count(*) FROM billing_payment WHERE status <> 'PENDING'").query(Long::class.java).single())
    }

    @Test
    fun `shop work can't write its own periods or trial record, or rewrite its billing history (P9_5f)`() {
        assertEquals(1, asShop(A) { count("SELECT count(*) FROM subscription_period") }, "it can read its own period")
        assertThrows<DataAccessException> {
            asShop(A) { app.sql("INSERT INTO subscription_period (id, business_id, plan, starts_at, ends_at, replies) VALUES (:id, :a, 'PRO', now(), now() + INTERVAL '30 days', 6000)").param("id", UUID.randomUUID()).param("a", A).update() }
        }
        assertThrows<DataAccessException> { asShop(A) { app.sql("UPDATE subscription_period SET ends_at = now() + INTERVAL '10 years'").update() } }
        assertThrows<DataAccessException> { asShop(A) { app.sql("DELETE FROM trial_number").update() } }
        assertThrows<DataAccessException> { asShop(A) { app.sql("UPDATE billing_event SET kind = 'X'").update() } }
        assertEquals(1, asShop(A) { count("SELECT count(*) FROM billing_event") })
    }

    @Test
    fun `no shop means no transaction, and no rows outside one`() {
        val refused = assertThrows<org.springframework.transaction.CannotCreateTransactionException> { tx.execute { count("SELECT count(*) FROM product") } }
        assertTrue(refused.cause is IllegalStateException, refused.toString())
        assertEquals(0, count("SELECT count(*) FROM product"), "outside a transaction nothing is visible")
        assertEquals(0, count("SELECT count(*) FROM business"))
        // Even after a shop's transaction on the same connection.
        asShop(A) { count("SELECT count(*) FROM product") }
        assertEquals(0, count("SELECT count(*) FROM product"))
    }

    @Test
    fun `the webhook queue and migration history are out of reach for shop work`() {
        assertThrows<DataAccessException> { asShop(A) { count("SELECT count(*) FROM webhook_event") } }
        assertThrows<DataAccessException> { asShop(A) { count("SELECT count(*) FROM flyway_schema_history") } }
        assertEquals(1, platform.run { count("SELECT count(*) FROM webhook_event") })
    }

    @Test
    fun `platform work sees every shop, and only for its own transaction`() {
        assertEquals(2, platform.run { count("SELECT count(*) FROM product") })
        assertEquals("PNID2", businesses.findByPhoneNumberId("PNID2")?.whatsappPhoneNumberId)
        assertEquals(0, count("SELECT count(*) FROM product"), "the platform role does not stay on the connection")
    }

    @Test
    fun `repositories can't read another shop even when handed its id`() {
        val shopB = businesses.findByPhoneNumberId("PNID2")!!
        TenantContext.asSystem(A) {
            assertNull(businesses.findById(B))
            assertThrows<DataAccessException> { shops.load(shopB) }  // B's business row is invisible
        }
    }

    @Test
    fun `permission checks - sellers can't confirm orders, agents can't edit the shop, nobody acts on another shop`() {
        asSeller(seller(A)) {
            assertThrows<AuthorizationDeniedException> { orders.confirm(A, customerOf[A]!!, orderOf[A]!!) }
            assertThrows<AuthorizationDeniedException> { admin.saveZone(B, "Madina", 100) }
            admin.saveZone(A, "Madina", 100)   // allowed: own shop, CATALOG_EDIT
        }
        TenantContext.asAgent(A) {
            assertThrows<AuthorizationDeniedException> { admin.setAgentEnabled(A, false) }
            assertThrows<AuthorizationDeniedException> { admin.saveZone(A, "Tema", 100) }
            assertThrows<AuthorizationDeniedException> { orders.confirm(B, customerOf[B]!!, orderOf[B]!!) }
            orders.confirm(A, customerOf[A]!!, orderOf[A]!!)   // allowed: own shop, ORDER_CONFIRM
        }
        assertEquals("CONFIRMED", owner.sql("SELECT status FROM customer_order WHERE id = :o").param("o", orderOf[A]!!).query(String::class.java).single())
        assertEquals("PENDING_CONFIRMATION", owner.sql("SELECT status FROM customer_order WHERE id = :o").param("o", orderOf[B]!!).query(String::class.java).single())
    }
}
