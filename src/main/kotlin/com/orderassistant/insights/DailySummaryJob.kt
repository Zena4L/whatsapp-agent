package com.orderassistant.insights

import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.security.PlatformDb
import com.orderassistant.security.TenantContext
import com.orderassistant.whatsapp.MessageSender
import com.orderassistant.whatsapp.WhatsAppAccountRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Date
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** A shop whose summary may be due: read across shops, decided in code. */
data class SummaryCandidate(val businessId: UUID, val zone: ZoneId, val hour: Int, val sentOn: LocalDate?)

/**
 * Phase I.9: builds the daily summary for one shop, and sends it to the seller's own phone (`business.handoff_phone`)
 * as an approved WhatsApp template. Each shop's work runs as that shop's system identity, so Row-Level Security still
 * applies; only [dueShops] reads across shops (allowed in `PlatformAccessTest`).
 */
@Service
@Profile("!eval")
class DailySummaryService(
    private val insights: InsightsRepository,
    private val businesses: BusinessRepository,
    private val accounts: WhatsAppAccountRepository,
    private val sender: MessageSender,
    private val platform: PlatformDb,
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    @Value("\${app.summary.template-name:daily_summary}") private val templateName: String,
    @Value("\${app.summary.template-language:en}") private val templateLanguage: String,
    @Value("\${app.insights.stale-cart-after:PT2H}") private val staleAfter: java.time.Duration,
    private val billing: com.orderassistant.billing.BillingService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Today so far, in the shop's own clock. Called by the Overview (as the seller) and by [send] (as the system). */
    fun build(businessId: UUID, now: Instant = Instant.now()): Summary {
        val zone = insights.timeZone(businessId)
        val today = Period.of(Period.TODAY, null, null, zone, LocalDate.ofInstant(now, zone))
        val business = checkNotNull(businesses.findById(businessId)) { "No business $businessId" }
        val (unpaidOrders, unpaidMinor) = insights.unpaid(businessId)
        return DailySummary.compose(
            DailySummary.Inputs(
                shopName = business.name,
                date = today.from,
                today = insights.kpis(businessId, today),
                attention = insights.attention(businessId, staleAfter, now),
                unpaidOrders = unpaidOrders,
                unpaidMinor = unpaidMinor,
                currency = business.currency,
                productNames = insights.productPrices(businessId).mapValues { it.value.first },
                planNotice = billing.notice(businessId, now)?.text,
            ),
        )
    }

    /** Shops with the summary on, a phone to send to and the assistant live, whose hour has come today. */
    fun dueShops(now: Instant): List<SummaryCandidate> = platform.run {
        jdbc.sql(
            """
            SELECT id, time_zone, summary_hour, summary_sent_on FROM business
            WHERE summary_enabled AND agent_enabled AND handoff_phone IS NOT NULL AND trim(handoff_phone) <> ''
            """.trimIndent(),
        ).query { rs, _ ->
            SummaryCandidate(rs.getObject("id", UUID::class.java), Period.zoneOf(rs.getString("time_zone")), rs.getInt("summary_hour"),
                rs.getDate("summary_sent_on")?.toLocalDate())
        }.list()
    }.filter { isDue(it, now) }

    /** Sends every due summary; returns how many went out. */
    fun runDue(now: Instant = Instant.now()): Int = dueShops(now).count {
        // One shop's failure (a bad row, a query error) must not stop the others' summaries.
        try {
            send(it.businessId, now)
        } catch (e: Exception) {
            log.warn("Daily summary for {} failed: {}", it.businessId, e.message, e)
            false
        }
    }

    /**
     * Sends one shop's summary, at most once per local day: the day is claimed first, and given back if WhatsApp
     * refuses, so the next run tries again.
     */
    fun send(businessId: UUID, now: Instant = Instant.now()): Boolean = TenantContext.asSystem(businessId) {
        val settings = insights.summarySettings(businessId)
        val zone = insights.timeZone(businessId)
        val today = LocalDate.ofInstant(now, zone)
        val to = settings.phone?.let(DailySummary::waNumber)
        val phoneNumberId = businesses.findById(businessId)?.whatsappPhoneNumberId ?: accounts.find(businessId)?.phoneNumberId
        when {
            !settings.enabled -> return@asSystem false
            to == null -> { log.warn("Daily summary for {} skipped: no usable phone number", businessId); return@asSystem false }
            phoneNumberId == null -> { log.warn("Daily summary for {} skipped: WhatsApp not connected", businessId); return@asSystem false }
        }
        // Built before the day is claimed: if building fails, the day stays unclaimed and the next run tries again.
        val summary = build(businessId, now)
        if (!claim(businessId, today)) return@asSystem false
        try {
            sender.sendBodyTemplate(phoneNumberId!!, to!!, templateName, templateLanguage, summary.params)
            log.info("Daily summary sent for {}", businessId)
            true
        } catch (e: Exception) {
            log.warn("Daily summary for {} failed; will retry: {}", businessId, e.message)
            tx.executeWithoutResult {
                jdbc.sql("UPDATE business SET summary_sent_on = :prev WHERE id = :b AND summary_sent_on = :d")
                    .param("prev", settings.sentOn?.let(Date::valueOf)).param("b", businessId).param("d", Date.valueOf(today)).update()
            }
            false
        }
    }

    private fun claim(businessId: UUID, today: LocalDate): Boolean = tx.execute {
        jdbc.sql("UPDATE business SET summary_sent_on = :d WHERE id = :b AND summary_enabled AND (summary_sent_on IS NULL OR summary_sent_on < :d)")
            .param("d", Date.valueOf(today)).param("b", businessId).update() == 1
    } == true

    companion object {
        fun isDue(c: SummaryCandidate, now: Instant): Boolean {
            val local = now.atZone(c.zone)
            return local.hour >= c.hour && (c.sentOn == null || c.sentOn.isBefore(local.toLocalDate()))
        }
    }
}

/** Phase I.9: checks for due summaries. Off unless `app.summary.enabled` (SUMMARY_ENABLED) is true: the template must be approved first. */
@Component
@Profile("!eval")
@ConditionalOnProperty(name = ["app.summary.enabled"], havingValue = "true")
class DailySummaryJob(private val summaries: DailySummaryService) {
    @Scheduled(cron = "\${app.summary.cron:0 */10 * * * *}")
    fun tick() {
        summaries.runDue()
    }
}
