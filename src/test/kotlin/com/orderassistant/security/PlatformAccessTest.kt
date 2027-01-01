package com.orderassistant.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Phase SEC.7: cross-shop database access (role oa_platform, outside RLS) is allowed only in these files.
 * Adding one is a security decision: extend the list in a reviewed change, with the reason in a comment there.
 */
class PlatformAccessTest {
    private val allowed = setOf(
        "security/TenantDatabase.kt",            // defines PlatformDb
        "messaging/Repositories.kt",             // routing by phone number id; dev seed business
        "whatsapp/WebhookEventRepository.kt",    // the webhook queue holds every shop's deliveries
        "whatsapp/WhatsAppAccountRepository.kt", // token lookup by sending number; one number, one shop check
        "console/SellerAccounts.kt",             // login by email; sign-up creates a shop
        "privacy/DataRetention.kt",              // clears raw payloads older than 30 days in every shop
        "insights/DailySummaryJob.kt",           // finds shops whose daily summary is due (ids and settings only); each send runs as that shop
        "billing/BillingJobs.kt",                // P9.5a: nightly end of lapsed periods; the operator's payment list, confirm and reject (OPERATOR only)
    )

    @Test
    fun `only the listed classes use the platform role`() {
        val root = File("src/main/kotlin/com/orderassistant")
        val users = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { "PlatformDb" in it || "oa_platform" in it } }
            .map { it.relativeTo(root).path }
            .toSet()
        assertEquals(allowed, users)
    }
}
