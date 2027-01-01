package com.orderassistant.site

import com.orderassistant.console.SellerPrincipal
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import java.time.Year

/** The public landing page (Look C, "ledger"). Static copy; a signed-in seller gets a link back to their shop. */
@Controller
@Profile("!eval")
class LandingController {
    @GetMapping("/")
    fun landing(@AuthenticationPrincipal seller: SellerPrincipal?, model: Model): String {
        model.addAttribute("signedIn", seller != null)
        model.addAttribute("year", Year.now().value)
        return "site/landing"
    }
}
