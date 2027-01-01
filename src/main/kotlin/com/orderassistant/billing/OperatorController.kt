package com.orderassistant.billing

import com.orderassistant.console.SellerPrincipal
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.util.UUID

/**
 * P9.5a: the operator's payments list (pilot: manual MoMo). Pages under `/operator/` need the OPERATOR authority
 * (SecurityConfig), granted at login to emails in APP_OPERATOR_EMAILS; [BillingJobs] checks it again.
 *
 * Model attributes (operator/payments.html): `payments` (pending [PaymentClaim]s with `shopName`), `currency`.
 */
@Controller
@Profile("!eval")
@RequestMapping("/operator/payments")
class OperatorController(private val jobs: BillingJobs, private val props: BillingProperties) {

    @GetMapping
    fun list(model: Model): String {
        model.addAttribute("payments", jobs.pending())
        model.addAttribute("currency", props.currency)
        return "operator/payments"
    }

    @PostMapping("/{id}/confirm")
    fun confirm(@AuthenticationPrincipal operator: SellerPrincipal, @PathVariable id: UUID, flash: RedirectAttributes): String {
        val outcome = jobs.confirm(id, operator.userId)
        flash.addFlashAttribute(if (outcome == PaymentOutcome.CONFIRMED) "notice" else "error",
            if (outcome == PaymentOutcome.CONFIRMED) "Payment confirmed." else "That payment was already handled.")
        return "redirect:/operator/payments"
    }

    @PostMapping("/{id}/reject")
    fun reject(@AuthenticationPrincipal operator: SellerPrincipal, @PathVariable id: UUID, flash: RedirectAttributes): String {
        val outcome = jobs.reject(id, operator.userId)
        flash.addFlashAttribute(if (outcome == PaymentOutcome.REJECTED) "notice" else "error",
            if (outcome == PaymentOutcome.REJECTED) "Payment rejected." else "That payment was already handled.")
        return "redirect:/operator/payments"
    }
}
