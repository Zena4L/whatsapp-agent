package com.orderassistant.domain

import java.time.Instant
import java.util.UUID

/** Domain types mirroring db/migration/V1__core_schema.sql (P2.1). Money is in minor units. */

data class Business(
    val id: UUID,
    val name: String,
    val whatsappPhoneNumberId: String?,
    val currency: String = "GHS",
)

data class Customer(
    val id: UUID,
    val businessId: UUID,
    /** WhatsApp user id as seen by this business (business-scoped id when Meta provides one, else wa_id). */
    val waUserId: String,
    val phone: String?,
    val displayName: String?,
)

data class Product(
    val id: UUID,
    val businessId: UUID,
    val code: String,
    val name: String,
    val aliases: List<String>,
    val priceMinor: Long,
    val active: Boolean = true,
)

data class Variant(
    val id: UUID,
    val businessId: UUID,
    val productId: UUID,
    val colour: String?,
    val size: String?,
    val stock: Int,
    val reserved: Int,
) {
    val available: Int get() = stock - reserved
}

enum class OrderStatus { PENDING_CONFIRMATION, CONFIRMED, PAID, PART_PAID, OUT_FOR_DELIVERY, DELIVERED, CANCELLED }

data class Order(
    val id: UUID,
    val businessId: UUID,
    val customerId: UUID,
    val status: OrderStatus,
    val deliveryLocation: String?,
    val deliveryTimeText: String?,
    val totalMinor: Long,
    val createdAt: Instant,
)

data class OrderItem(
    val id: UUID,
    val businessId: UUID,
    val orderId: UUID,
    val variantId: UUID,
    val qty: Int,
    val unitPriceMinor: Long,
)

data class Payment(
    val id: UUID,
    val businessId: UUID,
    val orderId: UUID,
    val provider: String,
    val providerRef: String,
    val amountMinor: Long,
    val status: String,
)

enum class Direction { IN, OUT }

data class AudioAsset(
    val id: UUID,
    val businessId: UUID,
    val messageLogId: UUID,
    val mediaId: String,
    val mimeType: String?,
    val sha256: String?,
    val storagePath: String?,
    val sizeBytes: Long?,
    val transcript: String?,
    val confidence: Double?,
)
