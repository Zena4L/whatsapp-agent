package com.orderassistant.whatsapp

import com.orderassistant.delivery.Pin
import java.time.Instant

enum class Modality { TEXT, VOICE_NOTE, AUDIO, BUTTON_REPLY, LIST_REPLY, IMAGE, LOCATION, UNSUPPORTED }

/**
 * Every inbound message, whatever its type, becomes one of these (core principle in PLAN.md),
 * so agent logic doesn't care whether it was text, a voice note or a button tap.
 */
data class NormalizedMessage(
    /** Cloud API phone number id that received it: identifies the business. */
    val businessPhoneNumberId: String,
    val waMessageId: String,
    /** Stable id for the customer as seen by this business: business-scoped id if present, else wa_id. */
    val customerUserId: String,
    /** Phone-number id (wa_id) if Meta sent one; may be null for username-only users. */
    val customerPhone: String?,
    val customerName: String?,
    val timestamp: Instant,
    val modality: Modality,
    /** Text, button/list title, or image caption. For voice notes: the transcript, once listened to (P4). */
    val text: String?,
    /** Media id for audio/images, to download later. */
    val mediaId: String? = null,
    val mimeType: String? = null,
    /** Id of the tapped button or list row. */
    val replyId: String? = null,
    /** context.id: the message the customer replied to (e.g. a product post), for "this one" (P3.5). */
    val replyToWaMessageId: String? = null,
    /** Catalog product the customer messaged from, if any. */
    val referredProductId: String? = null,
    /** A shared location pin (P D.4). */
    val location: Pin? = null,
    /** Original Meta message type, kept for logs. */
    val rawType: String?,
)
