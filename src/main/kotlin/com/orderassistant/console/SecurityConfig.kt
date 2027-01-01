package com.orderassistant.console

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.crypto.factory.PasswordEncoderFactories
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.savedrequest.HttpSessionRequestCache
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint
import org.springframework.security.web.util.matcher.AndRequestMatcher
import org.springframework.security.web.util.matcher.AnyRequestMatcher
import org.springframework.security.web.util.matcher.NegatedRequestMatcher
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler

/**
 * Phase S, S.2. The seller console needs a signed-in seller; Meta's webhooks stay public (they are checked by
 * their X-Hub-Signature-256) and are exempt from CSRF. Everything not listed is denied to anonymous users.
 */
@Configuration
@Profile("!eval")
class SecurityConfig {

    @Bean fun passwordEncoder(): PasswordEncoder = PasswordEncoderFactories.createDelegatingPasswordEncoder()

    @Bean fun securityContextRepository(): SecurityContextRepository = HttpSessionSecurityContextRepository()

    /** SEC.8: wrong-password limits per email and per address. */
    @Bean fun loginThrottle() = com.orderassistant.security.LoginThrottle()

    @Bean
    fun securityFilterChain(http: HttpSecurity, contexts: SecurityContextRepository, throttle: com.orderassistant.security.LoginThrottle): SecurityFilterChain {
        // Load the CSRF token on every request (not deferred): pages render it into forms and the htmx header.
        val csrfHandler = XorCsrfTokenRequestAttributeHandler().apply { setCsrfRequestAttributeName(null) }
        // Only a page the seller opened is remembered as where to land after logging in. Not htmx polls (Overview
        // attention, open chats), and not what the browser fetches on its own: a /favicon.ico request saved here
        // sent sellers to "/favicon.ico?continue" after login. A poll after the session ended sends the whole page
        // to the login screen instead of swapping the login form into a card.
        val htmx = RequestMatcher { it.getHeader("HX-Request") == "true" }
        val pageVisit = RequestMatcher { it.getHeader("Accept")?.contains("text/html") == true }
        val savedRequests = HttpSessionRequestCache().apply {
            setRequestMatcher(AndRequestMatcher(RequestMatcher { it.method == "GET" }, pageVisit, NegatedRequestMatcher(htmx)))
        }
        http
            .authorizeHttpRequests {
                it.requestMatchers("/webhooks/**").permitAll()
                it.requestMatchers("/", "/console/login", "/console/signup", "/console/assets/**", "/site/**", "/webjars/**", "/error", "/favicon.svg", "/favicon.ico").permitAll()
                it.requestMatchers("/console/**").hasRole("SELLER")
                // P9.5a: the platform operator's pages (payment confirmations); OPERATOR is granted at login (SellerAccounts).
                it.requestMatchers("/operator/**").hasAuthority(com.orderassistant.security.Authorities.OPERATOR)
                it.anyRequest().denyAll()
            }
            .csrf { it.ignoringRequestMatchers("/webhooks/**").csrfTokenRequestHandler(csrfHandler) }
            .securityContext { it.securityContextRepository(contexts) }
            .requestCache { it.requestCache(savedRequests) }
            .exceptionHandling {
                it.defaultAuthenticationEntryPointFor({ req, res, _ ->
                    res.setHeader("HX-Redirect", req.contextPath + "/console/login")
                    res.status = 401
                }, htmx)
                it.defaultAuthenticationEntryPointFor(LoginUrlAuthenticationEntryPoint("/console/login"), AnyRequestMatcher.INSTANCE)
            }
            .formLogin {
                it.loginPage("/console/login").loginProcessingUrl("/console/login")
                    .usernameParameter("email").defaultSuccessUrl("/console", false).permitAll()
            }
            .logout { it.logoutUrl("/console/logout").logoutSuccessUrl("/console/login?logout") }
            .headers { h ->
                h.contentSecurityPolicy { it.policyDirectives(CSP) }
                // SEC.8: page addresses (order and customer ids) don't leak to other sites; only the microphone is used.
                h.referrerPolicy { it.policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN) }
                h.permissionsPolicyHeader { it.policy(PERMISSIONS) }
            }
            .addFilterBefore(
                throttle.filter("/console/login", "/console/login?error"),
                org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter::class.java,
            )
        return http.build()
    }

    private companion object {
        /** Our own CSS and scripts only; htmx needs no inline eval. */
        const val CSP = "default-src 'self'; img-src 'self' data:; media-src 'self' blob:; style-src 'self'; script-src 'self'; " +
            "frame-ancestors 'none'; form-action 'self'; base-uri 'none'; object-src 'none'"
        /** The test chat records from the microphone; photos come from a file picker, so no camera. */
        const val PERMISSIONS = "microphone=(self), camera=(), geolocation=(), payment=(), usb=()"
    }
}
