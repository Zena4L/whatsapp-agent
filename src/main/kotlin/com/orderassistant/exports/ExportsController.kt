package com.orderassistant.exports

import com.orderassistant.console.SellerPrincipal
import com.orderassistant.insights.InsightsRepository
import com.orderassistant.insights.Period
import com.orderassistant.messaging.BusinessRepository
import org.springframework.context.annotation.Profile
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseBody
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID

/**
 * Phase I.8: CSV downloads for the signed-in seller's own shop. [period]: today, 7d, 30d or all (the default).
 * Responses are never cached: they hold customer names and numbers.
 */
@Controller
@Profile("!eval")
@RequestMapping("/console/exports")
class ExportsController(
    private val exports: ExportsRepository,
    private val insights: InsightsRepository,
    private val businesses: BusinessRepository,
) {

    @GetMapping("/customers.csv")
    @ResponseBody
    fun customers(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam(required = false) period: String?): ResponseEntity<ByteArray> {
        val r = range(seller.businessId, period)
        return csv("customers", seller.businessId, r, Exports.customers(exports.customers(seller.businessId, r.from, r.to), r.zone, currency(seller.businessId)))
    }

    @GetMapping("/orders.csv")
    @ResponseBody
    fun orders(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam(required = false) period: String?): ResponseEntity<ByteArray> {
        val r = range(seller.businessId, period)
        return csv("orders", seller.businessId, r, Exports.orders(exports.orderLines(seller.businessId, r.from, r.to), r.zone, currency(seller.businessId)))
    }

    @GetMapping("/lost-demand.csv")
    @ResponseBody
    fun lostDemand(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam(required = false) period: String?): ResponseEntity<ByteArray> {
        val shop = seller.businessId
        val r = range(shop, period)
        // Lost demand is counted from turns; "all" reaches back to the first one.
        val p = r.period ?: Period(Period.CUSTOM, r.zone, LocalDate.of(2020, 1, 1), LocalDate.now(r.zone))
        val names = insights.productPrices(shop).mapValues { it.value.first }
        val text = Exports.lostDemand(
            insights.lostDemand(shop, p, "STOCK", LIMIT), insights.lostDemand(shop, p, "PRODUCT", LIMIT),
            insights.lostDemand(shop, p, "NOT_SERVED", LIMIT), names, r.zone,
        )
        return csv("lost-demand", shop, r, text)
    }

    private data class Range(val key: String, val period: Period?, val zone: java.time.ZoneId) {
        val from get() = period?.start
        val to get() = period?.end
    }

    private fun range(shop: UUID, key: String?): Range {
        val zone = insights.timeZone(shop)
        return when (key) {
            Period.TODAY, Period.DAYS_7, Period.DAYS_30 -> Range(key, Period.of(key, null, null, zone), zone)
            else -> Range("all", null, zone)
        }
    }

    private fun csv(kind: String, shop: UUID, r: Range, text: String): ResponseEntity<ByteArray> {
        val name = Exports.filename(kind, businesses.findById(shop)?.name ?: "shop", r.key, LocalDate.now(r.zone))
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType("text", "csv", StandardCharsets.UTF_8))
            .body(text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun currency(shop: UUID) = businesses.findById(shop)?.currency ?: "GHS"

    private companion object { const val LIMIT = 1000 }
}
