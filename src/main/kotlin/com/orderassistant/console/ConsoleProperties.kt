package com.orderassistant.console

import org.springframework.boot.context.properties.ConfigurationProperties

/** Seller console settings (Phase S). */
@ConfigurationProperties("app.console")
data class ConsoleProperties(
    /** Base64 of 32 random bytes; encrypts sellers' WhatsApp tokens (APP_ENCRYPTION_KEY). Required to store a token. */
    val encryptionKey: String = "",
    /**
     * Lets a seller paste a phone number id and token themselves. Dev and early pilots only: real sellers connect
     * through Embedded Signup or with our help.
     */
    val manualConnectEnabled: Boolean = false,
    /**
     * Check a pasted token with Meta before connecting (SEC.8). Unset means: check, unless the Graph API is a local
     * fake (dev-chat, IntelliJ with graph-base-url=http://localhost:8099), where connect works as before: token optional.
     */
    val verifyManualConnect: Boolean? = null,
    /** Meta app id for Embedded Signup. Blank until we are a Tech Provider: the button is shown but disabled. */
    val metaAppId: String = "",
    /** SEC.8: new shops per hour from one address. */
    val signupsPerHour: Int = 5,
)
