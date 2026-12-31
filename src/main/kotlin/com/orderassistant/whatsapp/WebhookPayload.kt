package com.orderassistant.whatsapp

import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The parts of the WhatsApp Cloud API webhook payload we use. Unknown fields are ignored.
 * Field names follow Meta's documented payload; verify against real deliveries at P2.0.
 */
data class WebhookPayload(
    @param:JsonProperty("object") val objectType: String? = null,
    val entry: List<WebhookEntry> = emptyList(),
)

data class WebhookEntry(val id: String? = null, val changes: List<WebhookChange> = emptyList())

data class WebhookChange(val field: String? = null, val value: WebhookValue = WebhookValue())

data class WebhookValue(
    @param:JsonProperty("messaging_product") val messagingProduct: String? = null,
    val metadata: WebhookMetadata = WebhookMetadata(),
    val contacts: List<WebhookContact> = emptyList(),
    val messages: List<WebhookMessage> = emptyList(),
    val statuses: List<Map<String, Any?>> = emptyList(),
)

data class WebhookMetadata(
    @param:JsonProperty("display_phone_number") val displayPhoneNumber: String? = null,
    @param:JsonProperty("phone_number_id") val phoneNumberId: String? = null,
)

data class WebhookContact(
    @param:JsonProperty("wa_id") val waId: String? = null,
    /** Business-scoped user id, when Meta provides one (usernames). Name to be confirmed at P2.0. */
    @param:JsonProperty("user_id") val userId: String? = null,
    val profile: WebhookProfile? = null,
)

data class WebhookProfile(val name: String? = null)

data class WebhookMessage(
    val id: String? = null,
    val from: String? = null,
    @param:JsonProperty("from_user_id") val fromUserId: String? = null,
    val timestamp: String? = null,
    val type: String? = null,
    val text: TextBody? = null,
    val audio: MediaBody? = null,
    val image: MediaBody? = null,
    val interactive: InteractiveBody? = null,
    val button: ButtonBody? = null,
    val location: LocationBody? = null,
    val context: MessageContext? = null,
)

/** A shared location: a pin, optionally with the name and address of a place the customer picked. */
data class LocationBody(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val name: String? = null,
    val address: String? = null,
)

data class TextBody(val body: String? = null)

data class MediaBody(
    val id: String? = null,
    @param:JsonProperty("mime_type") val mimeType: String? = null,
    val sha256: String? = null,
    val caption: String? = null,
    val voice: Boolean? = null,
)

data class InteractiveBody(
    val type: String? = null,
    @param:JsonProperty("button_reply") val buttonReply: ReplyChoice? = null,
    @param:JsonProperty("list_reply") val listReply: ReplyChoice? = null,
)

data class ReplyChoice(val id: String? = null, val title: String? = null, val description: String? = null)

/** Quick-reply button on a template message. */
data class ButtonBody(val payload: String? = null, val text: String? = null)

data class MessageContext(
    val from: String? = null,
    val id: String? = null,
    /** Set when the customer messaged from a catalog product ("referred product"). */
    @param:JsonProperty("referred_product") val referredProduct: ReferredProduct? = null,
)

data class ReferredProduct(
    @param:JsonProperty("catalog_id") val catalogId: String? = null,
    @param:JsonProperty("product_retailer_id") val productRetailerId: String? = null,
)
