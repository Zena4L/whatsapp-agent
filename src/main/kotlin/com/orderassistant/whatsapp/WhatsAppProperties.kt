package com.orderassistant.whatsapp

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** WhatsApp Cloud API settings. Secrets come from env vars (.env), never from committed files. */
@ConfigurationProperties("app.whatsapp")
data class WhatsAppProperties(
    /** App secret, for X-Hub-Signature-256 verification. */
    val appSecret: String = "",
    /** Verify token for the GET handshake; must match the Meta webhook config. */
    val verifyToken: String = "",
    /** Permanent system-user token. */
    val accessToken: String = "",
    val graphBaseUrl: String = "https://graph.facebook.com",
    /** e.g. v2x.0, as shown in Meta's API Setup page. Required before sending. */
    val graphApiVersion: String = "",
    /** Reply "You said: ..." to inbound messages (Gate 2 check). */
    val echoEnabled: Boolean = false,
    val maxAttempts: Int = 3,
    val initialBackoff: Duration = Duration.ofMillis(500),
    val requestTimeout: Duration = Duration.ofSeconds(20),
)
