package com.orderassistant.whatsapp

import org.springframework.boot.context.properties.ConfigurationProperties

/** Dev conveniences (app.dev.*): a business for the test number and, optionally, a sample shop. */
@ConfigurationProperties("app.dev")
data class DevSeedProperties(
    /** Creates a business for this Cloud API phone number id if missing. */
    val seedPhoneNumberId: String = "",
    /** Catalog file to fill that business's shop from, if it has no products yet (e.g. eval/catalog.json). */
    val seedCatalog: String = "",
    val seedStock: Int = 5,
    val seedDeliveryFeeMinor: Long = 2500,
    val seedDescription: String? = "Sample shop for testing: shoes, dresses, t-shirts and bags.",
    val seedPolicies: String? = "Payment by mobile money after confirmation. Delivery in 1-2 days. Exchanges within 3 days if unworn.",
)
