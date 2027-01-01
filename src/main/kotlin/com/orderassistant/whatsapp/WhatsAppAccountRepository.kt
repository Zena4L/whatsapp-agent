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
class WhatsAppAccountRepository(
    private val jdbc: JdbcClient, private val platform: PlatformDb,
    @org.springframework.beans.factory.annotation.Value("\${app.console.encryption-key:}") private val hashKey: String = "",
) {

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
        oneTrialPerNumber(businessId, phoneNumberId)
        Unit
    }

    /**
     * P9.5f: one free trial per WhatsApp number. The first shop to connect a number keeps it; a later shop connecting
     * the same number has its running trial ended, so it must choose a plan. Only a keyed hash of the number is kept.
     */
    private fun oneTrialPerNumber(businessId: UUID, phoneNumberId: String) {
        val hash = numberHash(phoneNumberId, hashKey)
        jdbc.sql("INSERT INTO trial_number (number_hash, business_id) VALUES (:h, :b) ON CONFLICT (number_hash) DO NOTHING")
            .param("h", hash).param("b", businessId).update()
        val first = jdbc.sql("SELECT business_id FROM trial_number WHERE number_hash = :h").param("h", hash).query(UUID::class.java).single()
        if (first == businessId) return
        val ended = jdbc.sql("UPDATE subscription_period SET ends_at = now() WHERE business_id = :b AND plan = 'TRIAL' AND starts_at < now() AND ends_at > now()")
            .param("b", businessId).update()
        if (ended > 0) {
            jdbc.sql("INSERT INTO billing_event (id, business_id, kind, detail, actor) VALUES (:id, :b, 'TRIAL_ENDED', 'number already had a trial', 'system')")
                .param("id", UUID.randomUUID()).param("b", businessId).update()
        }
    }

    companion object {
        /** HMAC-SHA256 of the Meta phone number id, keyed with the app's encryption key (a fixed dev key when unset). */
        fun numberHash(phoneNumberId: String, key: String): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(key.ifBlank { "chatcounter-dev-trial-key" }.toByteArray(), "HmacSHA256"))
            return java.util.HexFormat.of().formatHex(mac.doFinal(phoneNumberId.trim().toByteArray()))
        }
    }
}
