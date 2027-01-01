package com.orderassistant.billing

import com.embabel.common.ai.model.ModelProvider
import com.orderassistant.asSeller
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.console.SellerUserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.authorization.AuthorizationDeniedException
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * P9.5a/f: the subscription flow. Trial at sign-up (with the plan picked on the landing page as the next plan), the
 * test checkout (start, renew, upgrade, downgrade, top-up), "I've paid" claims, grace while a claim is checked, the
 * operator's confirm and reject, test tools, one trial per WhatsApp number, and the switches.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class BillingIntegrationTest {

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
            registry.add("app.whatsapp.app-secret") { "secret" }
            registry.add("app.whatsapp.verify-token") { "verify" }
            registry.add("app.console.signups-per-hour") { "1000" }
            registry.add("app.webhooks.poll-interval") { "1h" }
            registry.add("app.billing.momo-number") { "0240000000" }
            registry.add("app.billing.operator-emails") { "Ops@ChatCounter.test, other@chatcounter.test" }
            registry.add("app.billing.fake-checkout") { "true" }
            registry.add("app.billing.test-tools") { "true" }
        }
    }

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var users: SellerUserRepository
    @Autowired lateinit var repo: BillingRepository
    @Autowired lateinit var jobs: BillingJobs
    @Autowired lateinit var billing: BillingService
    @Autowired lateinit var accounts: com.orderassistant.whatsapp.WhatsAppAccountRepository
    private val jdbc: JdbcClient by lazy { com.orderassistant.ownerJdbc(postgres) }

    @BeforeEach
    fun reset() {
        jdbc.sql("TRUNCATE usage_event, subscription_period, billing_event, trial_number, billing_payment, handoff, message_log, customer, whatsapp_account, seller_user, business CASCADE").update()
    }

    private fun signUp(shop: String, email: String, plan: String = ""): SellerPrincipal {
        mvc.perform(
            post("/console/signup").with(csrf())
                .param("shopName", shop).param("displayName", "Owner").param("email", email).param("password", "long-enough-password")
                .param("shopType", "GENERAL").param("plan", plan),
        ).andExpect(redirectedUrl("/console/connect"))
        return users.findByEmail(email)!!
    }

    private fun claim(seller: SellerPrincipal, kind: String, plan: String = "", ref: String = "MP240101.1234.A56789") =
        mvc.perform(post("/console/billing/paid").with(user(seller)).with(csrf()).param("kind", kind).param("plan", plan).param("momoRef", ref))
            .andExpect(redirectedUrl("/console/billing"))

    private fun pay(seller: SellerPrincipal, kind: String, plan: String = "") =
        mvc.perform(post("/console/billing/checkout").with(user(seller)).with(csrf()).param("kind", kind).param("plan", plan))
            .andExpect(redirectedUrl("/console/billing"))

    private fun paymentId(seller: SellerPrincipal): UUID =
        jdbc.sql("SELECT id FROM billing_payment WHERE business_id = :b AND status = 'PENDING' ORDER BY created_at DESC LIMIT 1")
            .param("b", seller.businessId).query(UUID::class.java).single()

    private fun <T : Any> column(sql: String, type: Class<T>, b: UUID): T = jdbc.sql(sql).param("b", b).query(type).single()!!

    private data class Row(val plan: String, val starts: Instant, val ends: Instant)

    private fun periods(b: UUID): List<Row> =
        jdbc.sql("SELECT plan, starts_at, ends_at FROM subscription_period WHERE business_id = :b ORDER BY starts_at").param("b", b)
            .query { rs, _ -> Row(rs.getString("plan"), rs.getTimestamp("starts_at").toInstant(), rs.getTimestamp("ends_at").toInstant()) }.list()

    private fun near(expected: Instant, actual: Instant) =
        assertTrue(Duration.between(expected, actual).abs() < Duration.ofMinutes(1), "$expected vs $actual")

    private fun plan(seller: SellerPrincipal) = asSeller(seller) { billing.state(seller.businessId).plan }

    @Test
    fun `a new shop starts a 14-day trial, keeps the plan picked on the landing page as its next plan`() {
        mvc.perform(get("/console/signup").param("plan", "BUSINESS")).andExpect(status().isOk)
            .andExpect(model().attribute("chosenPlan", org.hamcrest.Matchers.hasProperty<Any>("code", org.hamcrest.Matchers.equalTo(PlanCode.BUSINESS))))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("You picked <strong>Business</strong>")))
        mvc.perform(get("/console/signup").param("plan", "TRIAL")).andExpect(model().attributeDoesNotExist("chosenPlan"))

        val seller = signUp("Ama's Closet", "ama@shop.test", plan = "BUSINESS")
        val trial = periods(seller.businessId).single()
        assertEquals("TRIAL", trial.plan)
        assertEquals(14, Duration.between(trial.starts, trial.ends).toDays())
        assertEquals("BUSINESS", column("SELECT next_plan FROM business WHERE id = :b", String::class.java, seller.businessId))
        assertEquals("TRIAL_STARTED", column("SELECT kind FROM billing_event WHERE business_id = :b", String::class.java, seller.businessId))

        mvc.perform(get("/console/billing").with(user(seller))).andExpect(status().isOk)
            .andExpect(model().attribute("onTrial", true)).andExpect(model().attribute("planActive", true))
            .andExpect(model().attribute("voiceLocked", false)).andExpect(model().attribute("canTopUp", false))
            .andExpect(model().attributeExists("meter", "planCards", "paymentRows", "eventRows"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Test tools")))
    }

    @Test
    fun `the test checkout starts, renews, upgrades and downgrades plans and adds top-ups, then the claim limit kicks in`() {
        val seller = signUp("Ama's Closet", "ama@shop.test", plan = "BUSINESS")
        val b = seller.businessId
        mvc.perform(get("/console/billing/checkout").with(user(seller)).param("kind", "PLAN").param("plan", "BUSINESS")).andExpect(status().isOk)
            .andExpect(model().attribute("checkout", org.hamcrest.Matchers.hasProperty<Any>("appliedAs", org.hamcrest.Matchers.equalTo(AppliedAs.START))))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Test payment: no money moves")))
        mvc.perform(get("/console/billing/checkout").with(user(seller)).param("kind", "TOPUP"))
            .andExpect(redirectedUrl("/console/billing")).andExpect(flash().attribute("error", "A top-up needs a paid plan. Choose a plan first."))

        // Start: the trial ends now and Business runs 30 days.
        pay(seller, "PLAN", "BUSINESS").andExpect(flash().attribute("notice", "Payment received. You're on Business now."))
        val now = Instant.now()
        var rows = periods(b)
        assertEquals(listOf("TRIAL", "BUSINESS"), rows.map { it.plan })
        near(now, rows[0].ends)
        near(now.plus(Duration.ofDays(30)), rows[1].ends)
        assertEquals(PlanCode.BUSINESS, plan(seller))
        assertEquals(null, jdbc.sql("SELECT next_plan FROM business WHERE id = :b").param("b", b).query(String::class.java).optional().orElse(null))
        assertEquals("CONFIRMED START", column("SELECT status || ' ' || applied_as FROM billing_payment WHERE business_id = :b", String::class.java, b))
        assertTrue(column("SELECT momo_ref FROM billing_payment WHERE business_id = :b", String::class.java, b).startsWith("TEST-"))

        // Renew: queued after the current period.
        pay(seller, "PLAN", "BUSINESS").andExpect(flash().attribute("notice", "Payment received. Your next Business period is booked."))
        rows = periods(b)
        assertEquals(listOf("TRIAL", "BUSINESS", "BUSINESS"), rows.map { it.plan })
        assertEquals(rows[1].ends, rows[2].starts)
        mvc.perform(get("/console/billing").with(user(seller))).andExpect(model().attribute("upcoming", org.hamcrest.Matchers.hasSize<Any>(1)))

        // Upgrade: Pro now, the current Business period cut short, the queued one moved after Pro.
        pay(seller, "PLAN", "PRO").andExpect(flash().attribute("notice", "Payment received. You're on Pro now."))
        rows = periods(b)
        assertEquals(listOf("TRIAL", "BUSINESS", "PRO", "BUSINESS"), rows.map { it.plan })
        near(Instant.now(), rows[1].ends)
        assertEquals(rows[2].ends, rows[3].starts)
        assertEquals(30, Duration.between(rows[3].starts, rows[3].ends).toDays())
        assertEquals(PlanCode.PRO, plan(seller))

        // Downgrade: Starter after everything paid.
        pay(seller, "PLAN", "STARTER").andExpect(flash().attribute("notice", "Payment received. Starter starts when your current period ends."))
        rows = periods(b)
        assertEquals("STARTER", rows.last().plan)
        assertEquals(rows[3].ends, rows.last().starts)

        // Top-up on a paid plan.
        pay(seller, "TOPUP").andExpect(flash().attribute("notice", "Payment received. Your top-up replies are ready."))
        assertEquals(6300L, asSeller(seller) { billing.meter(b).allowance }, "Pro 6,000 plus a 300 top-up")

        // Five payment attempts an hour per shop.
        pay(seller, "TOPUP").andExpect(flash().attribute("error", "Too many payment attempts. Please try again in an hour."))
        assertEquals(5, column("SELECT count(*) FROM billing_payment WHERE business_id = :b", Int::class.java, b))
        assertEquals(listOf("START", "RENEW", "UPGRADE", "DOWNGRADE", "TOPUP"),
            jdbc.sql("SELECT kind FROM billing_event WHERE business_id = :b AND kind NOT IN ('TRIAL_STARTED') ORDER BY created_at").param("b", b).query(String::class.java).list())
    }

    @Test
    fun `I've paid creates a PENDING claim, grace keeps the assistant on, and the operator's confirm applies it`() {
        val ops = signUp("Platform", "ops@chatcounter.test")
        val seller = signUp("Ama's Closet", "ama@shop.test")

        claim(seller, "PLAN", "BUSINESS").andExpect(flash().attributeExists("notice"))
        val planPayment = paymentId(seller)
        assertEquals(24900L, column("SELECT amount_minor FROM billing_payment WHERE business_id = :b", Long::class.java, seller.businessId), "the price comes from config")

        // The trial ends while the claim is checked: grace.
        mvc.perform(post("/console/billing/test/end").with(user(seller)).with(csrf())).andExpect(redirectedUrl("/console/billing"))
        mvc.perform(get("/console/billing").with(user(seller))).andExpect(model().attribute("grace", true)).andExpect(model().attribute("planActive", true))
        assertTrue(asSeller(seller) { billing.canReply(seller.businessId) })

        // A seller can't confirm their own claim, on the operator page or directly.
        mvc.perform(post("/operator/payments/$planPayment/confirm").with(user(seller)).with(csrf())).andExpect(status().isForbidden)
        asSeller(seller) { assertThrows<AuthorizationDeniedException> { jobs.confirm(planPayment, seller.userId) } }
        assertEquals("PENDING", column("SELECT status FROM billing_payment WHERE business_id = :b", String::class.java, seller.businessId))

        mvc.perform(get("/operator/payments").with(user(ops))).andExpect(status().isOk)
            .andExpect(model().attribute("payments", org.hamcrest.Matchers.hasSize<Any>(1)))
        mvc.perform(post("/operator/payments/$planPayment/confirm").with(user(ops)).with(csrf()))
            .andExpect(redirectedUrl("/operator/payments")).andExpect(flash().attribute("notice", "Payment confirmed."))
        assertEquals(PlanCode.BUSINESS, plan(seller))
        near(Instant.now().plus(Duration.ofDays(30)), periods(seller.businessId).last().ends)
        assertEquals("operator:${ops.userId}", column("SELECT confirmed_by FROM billing_payment WHERE id = :b", String::class.java, planPayment))
        mvc.perform(get("/console/billing").with(user(seller))).andExpect(model().attribute("grace", false))

        // A double click confirms once.
        mvc.perform(post("/operator/payments/$planPayment/confirm").with(user(ops)).with(csrf()))
            .andExpect(flash().attribute("error", "That payment was already handled."))

        // The same MoMo transaction can't be claimed twice, by any shop, in any letter case.
        val other = signUp("Shop B", "b@shop.test")
        claim(other, "PLAN", "STARTER", ref = "mp240101.1234.a56789").andExpect(flash().attributeExists("error"))
        assertEquals(0, column("SELECT count(*) FROM billing_payment WHERE business_id = :b", Int::class.java, other.businessId))
    }

    @Test
    fun `a rejected claim changes nothing, bad claims are refused, and without a claim a lapsed trial stops`() {
        val ops = signUp("Platform", "ops@chatcounter.test")
        val seller = signUp("Ama's Closet", "ama@shop.test")
        claim(seller, "PLAN", "TRIAL").andExpect(flash().attribute("error", "Choose a plan."))
        claim(seller, "PLAN", "PRO", ref = "x").andExpect(flash().attributeExists("error"))
        claim(seller, "PLAN", "PRO", ref = "ABC 123; DROP").andExpect(flash().attributeExists("error"))
        assertEquals(0, column("SELECT count(*) FROM billing_payment WHERE business_id = :b", Int::class.java, seller.businessId))

        claim(seller, "PLAN", "PRO")
        mvc.perform(post("/operator/payments/${paymentId(seller)}/reject").with(user(ops)).with(csrf())).andExpect(flash().attribute("notice", "Payment rejected."))
        assertEquals("REJECTED", column("SELECT status FROM billing_payment WHERE business_id = :b", String::class.java, seller.businessId))
        assertEquals(PlanCode.TRIAL, plan(seller))

        mvc.perform(post("/console/billing/test/end").with(user(seller)).with(csrf()))
        assertFalse(asSeller(seller) { billing.canReply(seller.businessId) })
        mvc.perform(get("/console/billing").with(user(seller))).andExpect(model().attribute("planActive", false))
            .andExpect(model().attribute("billingNotice", org.hamcrest.Matchers.hasProperty<Any>("level", org.hamcrest.Matchers.equalTo(BillingNotice.Level.STOPPED))))
    }

    @Test
    fun `only listed emails get the operator authority, and only operators reach the operator pages`() {
        val ops = signUp("Platform", "ops@chatcounter.test")
        val seller = signUp("Ama's Closet", "ama@shop.test")
        assertTrue(ops.operator && ops.authorities.any { it.authority == "OPERATOR" })
        assertFalse(seller.operator || seller.authorities.any { it.authority == "OPERATOR" })

        mvc.perform(get("/operator/payments").with(user(seller))).andExpect(status().isForbidden)
        mvc.perform(get("/operator/payments")).andExpect(status().is3xxRedirection)
        mvc.perform(get("/operator/payments").with(user(ops))).andExpect(status().isOk)
    }

    @Test
    fun `a seller can't see, claim or pay for another shop`() {
        val a = signUp("Shop A", "a@shop.test")
        val b = signUp("Shop B", "b@shop.test")
        claim(a, "PLAN", "STARTER", ref = "SHOPAREF1")

        asSeller(b) {
            assertThrows<AuthorizationDeniedException> { repo.payments(a.businessId) }
            assertThrows<AuthorizationDeniedException> { repo.claim(a.businessId, "PLAN", PlanCode.PRO, 1, "X1234", null, Instant.now(), "x") }
            assertThrows<AuthorizationDeniedException> { jobs.fakeCheckout(a.businessId, "PLAN", PlanCode.PRO, b.userId) }
            assertThrows<AuthorizationDeniedException> { jobs.endPeriodNow(a.businessId, b.userId) }
            assertTrue(repo.payments(b.businessId).isEmpty())
        }
        mvc.perform(get("/console/billing").with(user(b))).andExpect(model().attribute("payments", org.hamcrest.Matchers.empty<Any>()))
        asSeller(a) { assertEquals(listOf("SHOPAREF1"), repo.payments(a.businessId).map { it.momoRef }) }
    }

    @Test
    fun `a WhatsApp number gets one free trial`() {
        val a = signUp("Shop A", "a@shop.test")
        val b = signUp("Shop B", "b@shop.test")
        asSeller(a) { accounts.connect(a.businessId, "PN-111", null, null, "MANUAL") }
        asSeller(a) { accounts.connect(a.businessId, "PN-222", null, null, "MANUAL") }
        asSeller(b) { accounts.connect(b.businessId, "PN-111", null, null, "MANUAL") }
        assertEquals(PlanCode.TRIAL, plan(a))
        assertFalse(asSeller(b) { billing.canReply(b.businessId) }, "PN-111 already had a trial with Shop A")
        assertTrue(jdbc.sql("SELECT kind FROM billing_event WHERE business_id = :b").param("b", b.businessId).query(String::class.java).list().contains("TRIAL_ENDED"))
        assertEquals(0, jdbc.sql("SELECT count(*) FROM trial_number WHERE number_hash LIKE '%PN-%'").query(Int::class.java).single(), "only a hash is kept")
    }

    @Test
    fun `the next plan can be set or cancelled, which silences the renewal notice`() {
        val seller = signUp("Ama's Closet", "ama@shop.test")
        mvc.perform(post("/console/billing/next").with(user(seller)).with(csrf()).param("plan", "PRO"))
            .andExpect(flash().attribute("notice", "Saved. Pro is your next plan."))
        assertEquals("PRO", column("SELECT next_plan FROM business WHERE id = :b", String::class.java, seller.businessId))
        mvc.perform(post("/console/billing/next").with(user(seller)).with(csrf()).param("plan", "NONE"))
        assertEquals("NONE", column("SELECT next_plan FROM business WHERE id = :b", String::class.java, seller.businessId))
        mvc.perform(post("/console/billing/next").with(user(seller)).with(csrf()).param("plan", "TRIAL")).andExpect(flash().attribute("error", "Choose a plan."))
    }

    @Test
    fun `the voice switch is locked on Starter, photos can be switched, Settings leaves both alone`() {
        val seller = signUp("Ama's Closet", "ama@shop.test")
        pay(seller, "PLAN", "STARTER")
        mvc.perform(get("/console/billing").with(user(seller))).andExpect(model().attribute("voiceLocked", true))

        mvc.perform(post("/console/billing/features").with(user(seller)).with(csrf()).param("voiceNotes", "false").param("photos", "false"))
            .andExpect(redirectedUrl("/console/billing"))
        val rules = { column("SELECT rules::text FROM business WHERE id = :b", String::class.java, seller.businessId) }
        assertTrue(rules().contains("\"voiceNotes\": true") && rules().contains("\"photos\": false"), rules())

        pay(seller, "PLAN", "BUSINESS")
        mvc.perform(post("/console/billing/features").with(user(seller)).with(csrf()).param("photos", "true"))
        assertTrue(rules().contains("\"voiceNotes\": false") && rules().contains("\"photos\": true"), rules())

        // Saving the Settings page keeps the switches as they are.
        mvc.perform(post("/console/settings").with(user(seller)).with(csrf()).param("away", "TAKE_ORDERS").param("fulfilment", "DELIVERY")
            .param("max_same_question", "2").param("haggling", "FIXED")).andExpect(flash().attribute("notice", "Saved your shop rules."))
        assertTrue(rules().contains("\"voiceNotes\": false"), rules())
    }
}
