package com.orderassistant.messaging

import com.orderassistant.domain.Business
import com.orderassistant.domain.Customer
import com.orderassistant.domain.Direction
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import com.orderassistant.security.PlatformDb
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Repository
@Profile("!eval")
class BusinessRepository(private val jdbc: JdbcClient, private val platform: PlatformDb) {

    /** Webhook routing: which shop owns this number. Cross-shop by nature, so it runs on the platform role. */
    fun findByPhoneNumberId(phoneNumberId: String): Business? = platform.run {
        jdbc.sql("SELECT $COLUMNS FROM business WHERE whatsapp_phone_number_id = :p")
            .param("p", phoneNumberId)
            .query { rs, _ -> map(rs) }.optional().orElse(null)
    }

    @Transactional(readOnly = true)
    fun findById(id: UUID): Business? =
        jdbc.sql("SELECT $COLUMNS FROM business WHERE id = :id").param("id", id)
            .query { rs, _ -> map(rs) }.optional().orElse(null)

    /** Creates the business for a phone number id if missing; returns it either way. Dev seed: live from the start. */
    fun ensure(name: String, phoneNumberId: String): Business = platform.run {
        val id = UUID.randomUUID()
        val created = jdbc.sql(
            "INSERT INTO business (id, name, whatsapp_phone_number_id, agent_enabled) VALUES (:id, :n, :p, TRUE) ON CONFLICT (whatsapp_phone_number_id) DO NOTHING",
        ).param("id", id).param("n", name).param("p", phoneNumberId).update() == 1
        // P9.5f: the dev shop starts a 14-day trial like any new shop (the 100 replies of application.yml's trial).
        if (created) {
            jdbc.sql("INSERT INTO subscription_period (id, business_id, plan, starts_at, ends_at, replies) VALUES (:id, :b, 'TRIAL', now(), now() + INTERVAL '14 days', 100)")
                .param("id", UUID.randomUUID()).param("b", id).update()
        }
        findByPhoneNumberId(phoneNumberId)!!
    }

    private companion object {
        const val COLUMNS = "id, name, whatsapp_phone_number_id, currency, country, languages, agent_enabled"

        fun map(rs: java.sql.ResultSet): Business {
            @Suppress("UNCHECKED_CAST")
            val languages = (rs.getArray("languages").array as Array<String>).toList()
            return Business(
                rs.getObject("id", UUID::class.java), rs.getString("name"), rs.getString("whatsapp_phone_number_id"),
                rs.getString("currency"), rs.getString("country"), languages, rs.getBoolean("agent_enabled"),
            )
        }
    }
}

@Repository
@Profile("!eval")
@Transactional
class CustomerRepository(private val jdbc: JdbcClient) {

    /** Finds or creates the customer; refreshes phone and display name when WhatsApp sends newer values. */
    fun upsert(businessId: UUID, waUserId: String, phone: String?, displayName: String?, isTest: Boolean = false): Customer =
        jdbc.sql(
            """
            INSERT INTO customer (id, business_id, wa_user_id, phone, display_name, is_test)
            VALUES (:id, :b, :u, :phone, :name, :test)
            ON CONFLICT (business_id, wa_user_id) DO UPDATE
              SET phone = COALESCE(EXCLUDED.phone, customer.phone),
                  display_name = COALESCE(EXCLUDED.display_name, customer.display_name)
            RETURNING id, business_id, wa_user_id, phone, display_name
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("u", waUserId)
            .param("phone", phone).param("name", displayName).param("test", isTest)
            .query { rs, _ ->
                Customer(
                    rs.getObject("id", UUID::class.java), rs.getObject("business_id", UUID::class.java),
                    rs.getString("wa_user_id"), rs.getString("phone"), rs.getString("display_name"),
                )
            }.single()

    fun pausedUntil(businessId: UUID, customerId: UUID): Instant? =
        jdbc.sql("SELECT bot_paused_until FROM customer WHERE id = :c AND business_id = :b")
            .param("c", customerId).param("b", businessId)
            .query { rs, _ -> rs.getTimestamp("bot_paused_until")?.toInstant() }.optional().orElse(null)
}

/** Phase I.4: true while the seller has taken over this customer's chat. */
fun CustomerRepository.botPaused(businessId: UUID, customerId: UUID): Boolean = pausedUntil(businessId, customerId)?.isAfter(Instant.now()) == true

data class LoggedMessage(val id: UUID, val handled: Boolean)

@Repository
@Profile("!eval")
@Transactional
class MessageLogRepository(private val jdbc: JdbcClient) {

    /**
     * P2.4: stores an inbound message once per WhatsApp message id.
     * Returns the row (new or existing) and whether it was already handled.
     */
    fun recordInbound(
        businessId: UUID, customerId: UUID, waMessageId: String, modality: String,
        text: String?, replyTo: String?, payloadJson: String?, sentAt: Instant = Instant.now(),
    ): LoggedMessage {
        jdbc.sql(
            """
            INSERT INTO message_log (id, business_id, customer_id, direction, wa_message_id, modality, text, reply_to_wa_message_id, payload, sent_at)
            VALUES (:id, :b, :c, 'IN', :w, :m, :t, :r, CAST(:p AS jsonb), :sent)
            ON CONFLICT (wa_message_id) WHERE direction = 'IN' DO NOTHING
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("c", customerId).param("w", waMessageId)
            .param("m", modality).param("t", text).param("r", replyTo).param("p", payloadJson)
            .param("sent", Timestamp.from(sentAt)).update()
        return jdbc.sql(
            "SELECT id, handled_at IS NOT NULL AS handled FROM message_log WHERE direction = 'IN' AND wa_message_id = :w AND business_id = :b",
        ).param("w", waMessageId).param("b", businessId)
            .query { rs, _ -> LoggedMessage(rs.getObject("id", UUID::class.java), rs.getBoolean("handled")) }
            .single()
    }

    /**
     * Claims an unhandled inbound message for one worker until the lease ends. False means it is already
     * handled or another worker holds it, so the caller must not run the handler.
     */
    fun claim(id: UUID, lease: Duration): Boolean =
        jdbc.sql(
            """
            UPDATE message_log SET claimed_until = now() + make_interval(secs => :lease)
            WHERE id = :id AND handled_at IS NULL AND (claimed_until IS NULL OR claimed_until < now())
            """.trimIndent(),
        ).param("id", id).param("lease", lease.toMillis() / 1000.0).update() == 1

    /** Gives a claim back after a failed attempt, so the retry can claim it at once. */
    fun release(id: UUID) {
        jdbc.sql("UPDATE message_log SET claimed_until = NULL WHERE id = :id AND handled_at IS NULL").param("id", id).update()
    }

    fun markHandled(id: UUID) {
        jdbc.sql("UPDATE message_log SET handled_at = now(), claimed_until = NULL WHERE id = :id").param("id", id).update()
    }

    fun recordOutbound(
        businessId: UUID, customerId: UUID?, waMessageId: String?, modality: String, text: String?, replyTo: String?,
        productId: UUID? = null, orderId: UUID? = null,
        /** AGENT (the bot), SELLER (typed in the console) or SYSTEM. */
        sentBy: String = "AGENT", sellerUserId: UUID? = null,
    ) {
        jdbc.sql(
            """
            INSERT INTO message_log (id, business_id, customer_id, direction, wa_message_id, modality, text, reply_to_wa_message_id,
                                     product_id, order_id, sent_by, seller_user_id)
            VALUES (:id, :b, :c, :d, :w, :m, :t, :r, :p, :o, :by, :seller)
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("c", customerId).param("d", Direction.OUT.name)
            .param("w", waMessageId).param("m", modality).param("t", text).param("r", replyTo)
            .param("p", productId).param("o", orderId).param("by", sentBy).param("seller", sellerUserId).update()
    }

    /**
     * Phase C.7: the product our latest message to this customer was about, if it was sent within [within] ("is it
     * available?" right after we answered about a pictured product).
     */
    fun lastOutboundProduct(businessId: UUID, customerId: UUID, within: java.time.Duration): UUID? =
        jdbc.sql(
            """
            SELECT product_id FROM message_log WHERE business_id = :b AND customer_id = :c AND direction = 'OUT'
              AND created_at > now() - make_interval(secs => :s) ORDER BY created_at DESC LIMIT 1
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).param("s", within.seconds.toDouble())
            .query { rs, _ -> rs.getObject("product_id", UUID::class.java) }.list().firstOrNull()

    /** P3.5: the product one of our own messages was about, looked up by its wamid ("this one" replies). */
    fun productOfOutbound(businessId: UUID, waMessageId: String): UUID? =
        jdbc.sql("SELECT product_id FROM message_log WHERE business_id = :b AND direction = 'OUT' AND wa_message_id = :w AND product_id IS NOT NULL")
            .param("b", businessId).param("w", waMessageId).query(UUID::class.java).optional().orElse(null)
}
