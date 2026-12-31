package com.orderassistant.whatsapp

import java.time.Instant

/** P2.6: Meta webhook payload -> [NormalizedMessage]s. Status updates (sent/delivered/read) are not messages. */
class InboundNormalizer {

    fun normalize(payload: WebhookPayload): List<NormalizedMessage> =
        payload.entry.flatMap { it.changes }
            .filter { it.field == null || it.field == "messages" }
            .flatMap { change -> normalizeValue(change.value) }

    private fun normalizeValue(value: WebhookValue): List<NormalizedMessage> {
        val phoneNumberId = value.metadata.phoneNumberId ?: return emptyList()
        return value.messages.mapNotNull { msg ->
            val id = msg.id ?: return@mapNotNull null
            val contact = value.contacts.firstOrNull { it.waId != null && it.waId == msg.from }
                ?: value.contacts.firstOrNull { it.userId != null && it.userId == msg.fromUserId }
                ?: value.contacts.singleOrNull()
            val userId = msg.fromUserId ?: contact?.userId ?: msg.from ?: contact?.waId ?: return@mapNotNull null
            val phone = msg.from ?: contact?.waId

            val base = NormalizedMessage(
                businessPhoneNumberId = phoneNumberId,
                waMessageId = id,
                customerUserId = userId,
                customerPhone = phone,
                customerName = contact?.profile?.name,
                timestamp = msg.timestamp?.toLongOrNull()?.let { Instant.ofEpochSecond(it) } ?: Instant.now(),
                modality = Modality.UNSUPPORTED,
                text = null,
                replyToWaMessageId = msg.context?.id,
                referredProductId = msg.context?.referredProduct?.productRetailerId,
                rawType = msg.type,
            )
            when (msg.type) {
                "text" -> base.copy(modality = Modality.TEXT, text = msg.text?.body)
                "audio" -> base.copy(
                    // voice=true marks a recorded voice note; otherwise a forwarded audio file
                    modality = if (msg.audio?.voice == false) Modality.AUDIO else Modality.VOICE_NOTE,
                    mediaId = msg.audio?.id,
                    mimeType = msg.audio?.mimeType,
                )
                "image" -> base.copy(
                    modality = Modality.IMAGE, text = msg.image?.caption,
                    mediaId = msg.image?.id, mimeType = msg.image?.mimeType,
                )
                "interactive" -> when (msg.interactive?.type) {
                    "button_reply" -> base.copy(
                        modality = Modality.BUTTON_REPLY,
                        text = msg.interactive.buttonReply?.title, replyId = msg.interactive.buttonReply?.id,
                    )
                    "list_reply" -> base.copy(
                        modality = Modality.LIST_REPLY,
                        text = msg.interactive.listReply?.title, replyId = msg.interactive.listReply?.id,
                    )
                    else -> base
                }
                "location" -> {
                    val loc = msg.location
                    if (loc?.latitude == null || loc.longitude == null) base
                    else base.copy(
                        modality = Modality.LOCATION,
                        // Text so the conversation and the message log show something readable.
                        text = "📍 " + (listOfNotNull(loc.name, loc.address).joinToString(", ").ifBlank { "Shared location" }),
                        location = com.orderassistant.delivery.Pin(loc.latitude, loc.longitude, loc.name, loc.address),
                    )
                }
                "button" -> base.copy(modality = Modality.BUTTON_REPLY, text = msg.button?.text, replyId = msg.button?.payload)
                else -> base
            }
        }
    }
}
