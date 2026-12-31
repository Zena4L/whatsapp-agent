package com.orderassistant.whatsapp

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** Inbox worker settings (app.webhooks.*). Not the WhatsApp client's own per-request retries. */
@ConfigurationProperties("app.webhooks")
data class WebhookProperties(
    val pollInterval: Duration = Duration.ofMillis(500),
    /** Event attempts before it is marked FAILED. */
    val maxAttempts: Int = 8,
    /** First retry delay; doubles after each failure (5s, 10s, 20s, ... about 10 minutes in total for 8 attempts). */
    val retryBackoff: Duration = Duration.ofSeconds(5),
    /** How long a worker owns an event or message before another worker may take it over. */
    val lease: Duration = Duration.ofMinutes(5),
    /** Largest webhook body accepted; Meta's deliveries are a few KB. Bigger bodies get 413 before anything is stored. */
    val maxBodyBytes: Int = 1_048_576,
)
