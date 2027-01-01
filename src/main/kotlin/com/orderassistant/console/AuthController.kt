package com.orderassistant.console

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping

@Controller
@Profile("!eval")
class AuthController(
    private val signups: SignupService, private val contexts: SecurityContextRepository, private val props: ConsoleProperties,
    private val plans: com.orderassistant.billing.Plans,
) {
    private val signupLimiter = com.orderassistant.security.RateLimiter()

    @GetMapping("/console/login")
    fun login() = "console/login"

    /** Phase C.6: the kinds of shop to start from, on the sign-up form. */
    @org.springframework.web.bind.annotation.ModelAttribute("presets")
    fun presets() = com.orderassistant.shop.Presets.all

    @GetMapping("/console/signup")
    fun signupForm(model: Model, @org.springframework.web.bind.annotation.RequestParam(defaultValue = "") plan: String): String {
        val chosen = chosen(plan)
        chosen?.let { model.addAttribute("chosenPlan", it) }
        model.addAttribute("form", SignupForm(plan = chosen?.code?.name ?: ""))
        return "console/signup"
    }

    /** P9.5f: the plan picked on the landing page, shown above the form (`chosenPlan`, or absent); every shop starts on the trial. */
    @org.springframework.web.bind.annotation.ModelAttribute("trialDays")
    fun trialDays() = plans.trialDays

    private fun chosen(plan: String) = com.orderassistant.billing.PlanCode.of(plan)?.takeIf { it.payable }?.let(plans::of)

    /** Creates the shop and its owner, then signs them in. */
    @PostMapping("/console/signup")
    fun signup(@ModelAttribute("form") form: SignupForm, model: Model, request: HttpServletRequest, response: HttpServletResponse): String {
        chosen(form.plan)?.let { model.addAttribute("chosenPlan", it) }
        // SEC.8: a few new shops an hour from one address, so nobody can fill the database or the models with shops.
        if (!signupLimiter.tryAcquire("signup:${request.remoteAddr}", props.signupsPerHour, java.time.Duration.ofHours(1))) {
            form.password = ""
            model.addAttribute("error", "Too many new shops from this connection. Please try again in an hour.")
            return "console/signup"
        }
        val seller = try {
            signups.signUp(form)
        } catch (e: SignupException) {
            form.password = ""
            model.addAttribute("error", e.message)
            return "console/signup"
        }
        request.getSession(false)?.let { request.changeSessionId() }
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken.authenticated(seller, null, seller.authorities)
        SecurityContextHolder.setContext(context)
        contexts.saveContext(context, request, response)
        return "redirect:/console/connect"
    }
}
