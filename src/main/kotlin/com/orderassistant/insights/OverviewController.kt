package com.orderassistant.insights

import com.orderassistant.console.ConsolePage
import com.orderassistant.console.SellerPrincipal
import com.orderassistant.messaging.BusinessRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Phase I.3: the shop's Overview, the first page once the assistant is live. Reads only. */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/overview")
class OverviewController(
    private val insights: InsightsRepository,
    private val businesses: BusinessRepository,
    private val summaries: DailySummaryService,
    @Value("\${app.summary.enabled:false}") private val summaryJobOn: Boolean,
    @Value("\${app.insights.stale-cart-after:PT2H}") private val staleCartAfter: Duration,
) {

    @GetMapping
    fun overview(
        @AuthenticationPrincipal seller: SellerPrincipal,
        @RequestParam(required = false) period: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        model: Model,
    ): String {
        val shop = seller.businessId
        val zone = insights.timeZone(shop)
        val p = Period.of(period, from, to, zone)
        // A single day has no shape on its own: the chart shows the week it ends.
        val chart = if (p.days == 1) Period(Period.DAYS_7, zone, p.to.minusDays(6), p.to) else p
        val view = Overview.build(
            Overview.Inputs(
                period = p,
                now = insights.kpis(shop, p),
                before = insights.kpis(shop, p.previous()),
                chartDays = insights.daily(shop, chart),
                revenueByDay = insights.dailyRevenue(shop, p),
                funnel = insights.funnel(shop, p),
                intents = insights.intents(shop, p),
                modalities = insights.modalities(shop, p),
                busy = insights.busyHours(shop, p),
                products = insights.topProducts(shop, p),
                regions = insights.regions(shop, p),
                firstTurnAt = insights.firstTurnAt(shop),
                currency = currency(shop),
            ),
        )
        model.addAttribute("active", "overview")
        model.addAttribute("v", view)
        model.addAttribute("summary", summaries.build(shop).text)
        val settings = insights.summarySettings(shop)
        model.addAttribute("summaryStatus", when {
            !settings.enabled -> "Turn on the daily summary in your shop profile to get this on WhatsApp every evening."
            settings.phone.isNullOrBlank() -> "Add your phone in your shop profile so we know where to send it."
            !summaryJobOn -> "Sending starts once WhatsApp approves the summary message. Until then it shows here."
            else -> "We send this to your WhatsApp every day at ${"%02d".format(settings.hour)}:00."
        })
        attention(shop, model)
        return "console/overview"
    }

    /** The "Needs your attention" card on its own, polled by htmx. */
    @GetMapping("/attention")
    fun attentionCard(@AuthenticationPrincipal seller: SellerPrincipal, model: Model): String {
        attention(seller.businessId, model)
        return "console/overview :: attention"
    }

    private fun attention(shop: UUID, model: Model) {
        val now = Instant.now()
        val names = insights.productPrices(shop).mapValues { it.value.first }
        model.addAttribute("attention", Overview.attention(insights.attention(shop, staleCartAfter, now), currency(shop), now, names, staleCartAfter))
    }

    private fun currency(shop: UUID) = businesses.findById(shop)?.currency ?: "GHS"
}
