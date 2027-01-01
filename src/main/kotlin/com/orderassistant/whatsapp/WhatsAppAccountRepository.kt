package com.orderassistant.whatsapp

import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import org.springframework.security.access.prepost.PreAuthorize
import com.orderassistant.security.PlatformDb
import java.time.Instant
import java.util.UUID

data class WhatsAppAccount(
    val businessId: UUID,
    val phoneNumberId: String,
    val displayPhone: String?,
    val connectedVia: String,
    val connectedAt: Instant,
    val hasOwnToken: Boolean,
)

/** A connected number's encrypted token; [encrypted] is null for a number connected without one (before SEC.8). */
data class ConnectedToken(val encrypted: String?)

class PhoneNumberTakenException(phoneNumberId: String) : RuntimeException("Phone number id $phoneNumberId is connected to another shop")

/** A business's connected WhatsApp number and its encrypted token (Phase S, G1). */
@Repository
@Profile("!eval")
class WhatsAppAccountRepository(private val jdbc: JdbcClient, private val platform: PlatformDb) {

    @Transactional(readOnly = true)
    fun find(businessId: UUID): WhatsAppAccount? =
        jdbc.sql(
            "SELECT business_id, phone_number_id, display_phone, connected_via, connected_at, access_token_enc IS NOT NULL AS own FROM whatsapp_account WHERE business_id = :b",
        ).param("b", businessId).query { rs, _ ->
            WhatsAppAccount(
                rs.getObject("business_id", UUID::class.java), rs.getString("phone_number_id"), rs.getString("display_phone"),
                rs.getString("connected_via"), rs.getTimestamp("connected_at").toInstant(), rs.getBoolean("own"),
            )
        }.optional().orElse(null)

    /**
     * The sending number's account: whether a shop connected it and its encrypted token (null when it has none).
     * Null when no shop connected the number (the platform's own number). Only the WhatsApp client's sending path
     * calls this; it looks up by the sending number, on the platform role.
     */
    fun tokenFor(phoneNumberId: String): ConnectedToken? = platform.run {
        jdbc.sql("SELECT access_token_enc FROM whatsapp_account WHERE phone_number_id = :p")
            .param("p", phoneNumberId).query { rs, _ -> ConnectedToken(rs.getString("access_token_enc")) }.optional().orElse(null)
    }

    /**
     * Connects (or reconnects) a number to a business and points webhook routing at it
     * (business.whatsapp_phone_number_id). Throws [PhoneNumberTakenException] if another shop has it.
     * Checking other shops' numbers is cross-shop, so this runs on the platform role after the permission check.
     */
    @PreAuthorize("hasAuthority('WHATSAPP_CONNECT') and @tenant.owns(#businessId)")
    fun connect(businessId: UUID, phoneNumberId: String, displayPhone: String?, encryptedToken: String?, via: String) = platform.run {
        val owner = jdbc.sql("SELECT id FROM business WHERE whatsapp_phone_number_id = :p")
            .param("p", phoneNumberId).query(UUID::class.java).optional().orElse(null)
        if (owner != null && owner != businessId) throw PhoneNumberTakenException(phoneNumberId)
        val accountOwner = jdbc.sql("SELECT business_id FROM whatsapp_account WHERE phone_number_id = :p")
            .param("p", phoneNumberId).query(UUID::class.java).optional().orElse(null)
        if (accountOwner != null && accountOwner != businessId) throw PhoneNumberTakenException(phoneNumberId)

        jdbc.sql("UPDATE business SET whatsapp_phone_number_id = :p WHERE id = :b").param("p", phoneNumberId).param("b", businessId).update()
        jdbc.sql(
            """
            INSERT INTO whatsapp_account (business_id, phone_number_id, display_phone, access_token_enc, connected_via)
            VALUES (:b, :p, :d, :t, :v)
            ON CONFLICT (business_id) DO UPDATE SET phone_number_id = EXCLUDED.phone_number_id, display_phone = EXCLUDED.display_phone,
                access_token_enc = EXCLUDED.access_token_enc, connected_via = EXCLUDED.connected_via, connected_at = now()
            """.trimIndent(),
        ).param("b", businessId).param("p", phoneNumberId).param("d", displayPhone).param("t", encryptedToken).param("v", via).update()
        Unit
    }
}
