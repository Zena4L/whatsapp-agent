package com.orderassistant.console

import org.springframework.context.annotation.Profile
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.CredentialsContainer
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.userdetails.UserDetails
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import com.orderassistant.security.Authorities
import com.orderassistant.security.PlatformDb
import com.orderassistant.security.TenantPrincipal
import java.util.UUID

/** The signed-in seller. Every console query is scoped by [businessId]. */
class SellerPrincipal(
    val userId: UUID,
    override val businessId: UUID,
    val email: String,
    val displayName: String,
    private var passwordHash: String?,
    /** P9.5a: the platform operator (email listed in APP_OPERATOR_EMAILS): may confirm sellers' payments. */
    val operator: Boolean = false,
) : UserDetails, CredentialsContainer, TenantPrincipal {
    override fun getAuthorities(): Collection<GrantedAuthority> =
        if (operator) Authorities.SELLER + org.springframework.security.core.authority.SimpleGrantedAuthority(Authorities.OPERATOR) else Authorities.SELLER
    override fun getPassword(): String? = passwordHash
    override fun getUsername(): String = email
    override fun eraseCredentials() { passwordHash = null }
}

@Repository
@Profile("!eval")
class SellerUserRepository(
    private val jdbc: JdbcClient, private val platform: PlatformDb,
    private val billing: com.orderassistant.billing.BillingProperties,
) {
    /** P9.5a: operator emails, compared ignoring case. */
    private val operators: Set<String> by lazy { billing.operatorEmails.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet() }


    /** Login lookup: before sign-in there is no shop yet, so this runs on the platform role. */
    fun findByEmail(email: String): SellerPrincipal? = platform.run {
        jdbc.sql("SELECT id, business_id, email, display_name, password_hash FROM seller_user WHERE lower(email) = lower(:e)")
            .param("e", email.trim())
            .query { rs, _ ->
                SellerPrincipal(
                    rs.getObject("id", UUID::class.java), rs.getObject("business_id", UUID::class.java),
                    rs.getString("email"), rs.getString("display_name"), rs.getString("password_hash"),
                    operator = rs.getString("email").trim().lowercase() in operators,
                )
            }.optional().orElse(null)
    }

    /** Called inside [SignupService]'s platform transaction. */
    fun emailTaken(email: String): Boolean =
        jdbc.sql("SELECT count(*) FROM seller_user WHERE lower(email) = lower(:e)").param("e", email.trim()).query(Long::class.java).single() > 0

    /** Called inside [SignupService]'s platform transaction. */
    fun insert(businessId: UUID, email: String, displayName: String, passwordHash: String): UUID {
        val id = UUID.randomUUID()
        jdbc.sql("INSERT INTO seller_user (id, business_id, email, display_name, password_hash) VALUES (:id, :b, :e, :n, :h)")
            .param("id", id).param("b", businessId).param("e", email.trim()).param("n", displayName.trim()).param("h", passwordHash).update()
        return id
    }
}

@Service
@Profile("!eval")
class SellerUserDetailsService(private val users: SellerUserRepository) : UserDetailsService {
    override fun loadUserByUsername(username: String): UserDetails =
        users.findByEmail(username) ?: throw UsernameNotFoundException("No seller with that email")
}

data class SignupForm(
    var shopName: String = "",
    var displayName: String = "",
    var email: String = "",
    var password: String = "",
    /** Phase C.6: a [com.orderassistant.shop.ShopType] name; its preset fills the new shop's settings. */
    var shopType: String = "",
    /** P9.5f: the plan picked on the landing page (STARTER, BUSINESS, PRO); every shop still starts on the free trial. */
    var plan: String = "",
)

class SignupException(message: String) : RuntimeException(message)

/** Creates a shop (not live, no number yet) and its owner (Phase S, G5). */
@Service
@Profile("!eval")
class SignupService(
    private val jdbc: JdbcClient, private val users: SellerUserRepository, private val encoder: PasswordEncoder, private val platform: PlatformDb,
    private val plans: com.orderassistant.billing.Plans,
    private val clock: com.orderassistant.billing.BillingClock,
) {

    /** Creates a new shop, and checks the email across all shops: platform role, one transaction. */
    fun signUp(form: SignupForm): SellerPrincipal {
        val shopName = form.shopName.trim()
        val email = form.email.trim()
        if (shopName.isEmpty()) throw SignupException("Enter your shop's name.")
        // SEC.8: names go into pages and prompts; emails have a standard maximum.
        if (shopName.length > MAX_NAME) throw SignupException("Use a shop name of at most $MAX_NAME characters.")
        if (form.displayName.trim().length > MAX_NAME) throw SignupException("Use a name of at most $MAX_NAME characters.")
        if (email.length > MAX_EMAIL) throw SignupException("Enter a valid email address.")
        val type = com.orderassistant.shop.ShopType.of(form.shopType) ?: throw SignupException("Choose what kind of shop you have.")
        if (form.displayName.isBlank()) throw SignupException("Enter your name.")
        if (!emailPattern.matches(email)) throw SignupException("Enter a valid email address.")
        if (form.password.length < MIN_PASSWORD) throw SignupException("Use a password of at least $MIN_PASSWORD characters.")
        // BCrypt reads at most 72 bytes and Spring Security refuses longer input (it was a 500 for long passphrases).
        if (form.password.toByteArray(Charsets.UTF_8).size > MAX_PASSWORD_BYTES) throw SignupException("Use a password of at most $MAX_PASSWORD_BYTES characters.")
        val hash = encoder.encode(form.password)!!
        return try {
            val next = com.orderassistant.billing.PlanCode.of(form.plan)?.takeIf { it.payable }
            platform.run { create(com.orderassistant.agent.PromptText.clean(shopName, MAX_NAME), email, com.orderassistant.agent.PromptText.clean(form.displayName, MAX_NAME), hash, type, next) }
        } catch (e: DuplicateKeyException) {
            // Two sign-ups with the same email at the same moment: the unique index catches the second.
            throw SignupException(EMAIL_TAKEN)
        }
    }

    private fun create(
        shopName: String, email: String, displayName: String, hash: String, type: com.orderassistant.shop.ShopType,
        next: com.orderassistant.billing.PlanCode?,
    ): SellerPrincipal {
        if (users.emailTaken(email)) throw SignupException(EMAIL_TAKEN)
        val businessId = UUID.randomUUID()
        // P9.5f: every new shop starts a free trial; a plan picked on the landing page is its next plan.
        jdbc.sql("INSERT INTO business (id, name, agent_enabled, next_plan) VALUES (:id, :n, FALSE, :next)")
            .param("id", businessId).param("n", shopName).param("next", next?.name).update()
        val now = clock.now()
        val trial = plans.of(com.orderassistant.billing.PlanCode.TRIAL)
        com.orderassistant.billing.BillingSql.insertPeriod(jdbc, businessId,
            com.orderassistant.billing.NewPeriod(trial.code, now, now.plus(java.time.Duration.ofDays(trial.days.toLong())), trial.replies))
        com.orderassistant.billing.BillingSql.event(jdbc, businessId, "TRIAL_STARTED", next?.let { "next plan ${it.name}" }, "signup", now)
        com.orderassistant.shop.Presets.apply(jdbc, businessId, com.orderassistant.shop.Presets.of(type))
        val userId = users.insert(businessId, email, displayName, hash)
        return SellerPrincipal(userId, businessId, email, displayName.trim(), null)
    }

    private companion object {
        const val MIN_PASSWORD = 10
        const val MAX_NAME = 100
        const val MAX_EMAIL = 254
        const val MAX_PASSWORD_BYTES = 72
        const val EMAIL_TAKEN = "There is already an account with that email. Log in instead."
        val emailPattern = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")
    }
}
