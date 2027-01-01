package com.orderassistant.site

import com.orderassistant.console.SellerPrincipal
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import java.time.Year

/** The public landing page (Look C, "ledger"). Static copy plus the plans from config; a signed-in seller gets a link back to their shop. */
@Controller
@Profile("!eval")
class LandingController(private val plans: com.orderassistant.billing.Plans, private val billing: com.orderassistant.billing.BillingProperties) {
    @GetMapping("/")
    fun landing(@AuthenticationPrincipal seller: SellerPrincipal?, model: Model): String {
        model.addAttribute("signedIn", seller != null)
        model.addAttribute("year", Year.now().value)
        // P9.5: plans and prices from app.billing (approved by the human 2027-01-01).
        model.addAttribute("pricing", PricingView.of(plans, billing))
        return "site/landing"
    }
}
