package com.orderassistant.privacy

import com.orderassistant.security.PlatformDb
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** SEC.8: how long raw WhatsApp deliveries are kept (Ghana Data Protection Act 843: keep no longer than needed). */
@ConfigurationProperties("app.privacy")
data class PrivacyProperties(
    /** Days after which the raw webhook body and the raw message payload are cleared. The text and orders stay. */
    val payloadDays: Int = 30,
)

@Configuration
@EnableConfigurationProperties(PrivacyProperties::class)
class PrivacyConfig

/**
 * Clears raw payloads older than [PrivacyProperties.payloadDays] for every shop, so it runs on the platform role
 * (listed in PlatformAccessTest). Only finished webhook events are touched: a pending one still needs its body.
 */
@Component
@Profile("!eval")
class PayloadPurge(private val jdbc: JdbcClient, private val platform: PlatformDb, private val props: PrivacyProperties) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Purged(val webhookEvents: Int, val messages: Int)

    fun run(): Purged = platform.run {
        val days = props.payloadDays.coerceAtLeast(1)
        val events = jdbc.sql(
            """
            UPDATE webhook_event SET payload = '{}'::jsonb
            WHERE status IN ('DONE', 'FAILED') AND coalesce(processed_at, received_at) < now() - make_interval(days => :d)
              AND payload <> '{}'::jsonb
            """.trimIndent(),
        ).param("d", days).update()
        val messages = jdbc.sql(
            "UPDATE message_log SET payload = NULL WHERE payload IS NOT NULL AND created_at < now() - make_interval(days => :d)",
        ).param("d", days).update()
        Purged(events, messages)
    }.also { if (it.webhookEvents + it.messages > 0) log.info("Cleared raw payloads older than {} days: {} webhook events, {} messages", props.payloadDays, it.webhookEvents, it.messages) }

    @Scheduled(cron = "\${app.privacy.purge-cron:0 17 3 * * *}")
    fun nightly() {
        run()
    }
}
