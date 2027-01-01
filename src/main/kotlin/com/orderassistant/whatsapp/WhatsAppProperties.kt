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
    /** Longest a media download may take in all, headers and body (SEC.8). */
    val downloadDeadline: Duration = Duration.ofSeconds(60),
    /** Media hosts allowed besides Meta's, for a local fake Graph API only (dev-chat sets `localhost`). */
    val extraMediaHosts: List<String> = emptyList(),
    /** The platform's own number (WHATSAPP_PHONE_NUMBER_ID): the only one that may send with [accessToken] while a shop has connected it. */
    val platformPhoneNumberId: String = "",
) {
    /**
     * True when the Graph API is a fake on this machine (dev-chat on localhost:8099, tests): nothing reaches Meta,
     * so connect-by-hand skips the Meta check and numbers may send with the platform token, as before SEC.8.
     */
    val localGraph: Boolean
        get() = runCatching { java.net.URI.create(graphBaseUrl).host }.getOrNull()?.lowercase() in LOCAL_HOSTS

    private companion object {
        val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "[::1]", "::1")
    }
}
