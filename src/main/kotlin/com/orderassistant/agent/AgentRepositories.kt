package com.orderassistant.agent

import com.orderassistant.delivery.Pin
import com.embabel.chat.AssistantMessage
import com.embabel.chat.Conversation
import com.embabel.chat.ConversationFactory
import com.embabel.chat.ConversationStoreType
import com.embabel.chat.Message
import com.embabel.chat.UserMessage
import com.embabel.chat.support.InMemoryConversation
import com.orderassistant.intent.CustomerIntent
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import org.springframework.security.access.prepost.PreAuthorize
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue
import java.time.Duration
import com.orderassistant.shop.Booking
import com.orderassistant.shop.ItemDetail
import java.util.UUID

@Repository
@Profile("!eval")
@Transactional
class ConversationStateRepository(private val jdbc: JdbcClient, private val mapper: ObjectMapper) {

    /** A draft older than [maxAge] is dropped: the customer has moved on. */
    fun load(businessId: UUID, customerId: UUID, maxAge: Duration): ConversationState =
        jdbc.sql(
            """
            SELECT draft::text AS draft, asked, pin::text AS pin, details::text AS details, booking::text AS booking, pickup FROM conversation_state
            WHERE business_id = :b AND customer_id = :c AND updated_at > now() - make_interval(secs => :age)
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).param("age", maxAge.toSeconds().toDouble())
            .query { rs, _ ->
                ConversationState(
                    draft = rs.getString("draft")?.let { mapper.readValue<CustomerIntent>(it) },
                    asked = rs.getString("asked")?.let { parseAsked(it) },
                    pin = rs.getString("pin")?.let { mapper.readValue<Pin>(it) },
                    details = rs.getString("details")?.let { mapper.readValue<List<ItemDetail>>(it) }.orEmpty(),
                    booking = rs.getString("booking")?.let { mapper.readValue<Booking>(it) } ?: Booking(),
                    pickup = rs.getObject("pickup") as Boolean?,
                )
            }.optional().orElse(ConversationState())

    fun save(businessId: UUID, customerId: UUID, state: ConversationState) {
        jdbc.sql(
            """
            INSERT INTO conversation_state (business_id, customer_id, draft, asked, pin, details, booking, pickup, updated_at)
            VALUES (:b, :c, CAST(:d AS jsonb), :a, CAST(:p AS jsonb), CAST(:x AS jsonb), CAST(:k AS jsonb), CAST(:u AS boolean), now())
            ON CONFLICT (business_id, customer_id) DO UPDATE
                SET draft = EXCLUDED.draft, asked = EXCLUDED.asked, pin = EXCLUDED.pin, details = EXCLUDED.details,
                    booking = EXCLUDED.booking, pickup = EXCLUDED.pickup, updated_at = now()
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId)
            .param("d", state.draft?.let { mapper.writeValueAsString(it) })
            .param("a", state.asked?.let { "${it.field}:${it.itemIndex}:${it.times}" + (it.option?.let { o -> ":$o" } ?: "") })
            .param("p", state.pin?.let { mapper.writeValueAsString(it) })
            .param("x", state.details.takeIf { it.isNotEmpty() }?.let { mapper.writeValueAsString(it) })
            .param("k", state.booking.takeIf { it != Booking() }?.let { mapper.writeValueAsString(it) })
            .param("u", state.pickup?.toString()).update()
    }

    fun clear(businessId: UUID, customerId: UUID) = save(businessId, customerId, ConversationState())

    companion object {
        /** "FIELD:item" (before P D.4), "FIELD:item:times", or "OPTION:item:times:option" (Phase C.1). */
        internal fun parseAsked(s: String): Asked? {
            val parts = s.split(":", limit = 4).takeIf { it.size >= 2 } ?: return null
            val (field, legacyOption) = Field.parse(parts[0]) ?: return null
            val index = parts[1].toIntOrNull() ?: return null
            return Asked(field, index, parts.getOrNull(2)?.toIntOrNull() ?: 1, parts.getOrNull(3) ?: legacyOption)
        }
    }
}

@Repository
@Profile("!eval")
@Transactional
class HandoffRepository(private val jdbc: JdbcClient) {
    @PreAuthorize("hasAuthority('HANDOFF_CREATE') and @tenant.owns(#businessId)")
    fun open(businessId: UUID, customerId: UUID, messageLogId: UUID?, reason: String) {
        jdbc.sql("INSERT INTO handoff (id, business_id, customer_id, message_log_id, reason) VALUES (:id, :b, :c, :m, :r)")
            .param("id", UUID.randomUUID()).param("b", businessId).param("c", customerId)
            .param("m", messageLogId).param("r", reason).update()
    }

    /** P9.5a: whether this customer already has an open handoff (not resolved yet). */
    @PreAuthorize("@tenant.owns(#businessId)")
    @Transactional(readOnly = true)
    fun isOpen(businessId: UUID, customerId: UUID): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM handoff WHERE business_id = :b AND customer_id = :c AND resolved_at IS NULL)")
            .param("b", businessId).param("c", customerId).query(Boolean::class.java).single()
}

/**
 * P3.1 conversation storage: Embabel conversations are read from `message_log`, where every inbound message
 * (WebhookProcessor) and every reply (WhatsAppOutbox) is already stored. Nothing is kept in memory between
 * messages, so history survives restarts and needs no second store (see Decision Log).
 *
 * Conversation id = "businessId:customerId". Only inbound messages already handled are loaded, so the message
 * being handled now is not in the history twice (the chat session adds it).
 */
@Repository
@Profile("!eval")
@Transactional
class MessageLogConversationFactory(private val jdbc: JdbcClient) : ConversationFactory {

    override val storeType: ConversationStoreType = ConversationStoreType.STORED

    override fun create(id: String): Conversation = InMemoryConversation(id = id, persistent = true)

    override fun load(id: String): Conversation? = load(id, HISTORY_LIMIT)

    fun load(id: String, limit: Int): Conversation? {
        val (businessId, customerId) = parseId(id) ?: return null
        val messages = jdbc.sql(
            """
            SELECT direction, text, modality, sent_at FROM (
                SELECT direction, text, modality, sent_at FROM message_log
                WHERE business_id = :b AND customer_id = :c AND text IS NOT NULL
                  AND (direction = 'OUT' OR handled_at IS NOT NULL)
                ORDER BY sent_at DESC LIMIT :n
            ) recent ORDER BY sent_at
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).param("n", limit)
            .query { rs, _ ->
                val text = rs.getString("text")
                val at = rs.getTimestamp("sent_at").toInstant()
                if (rs.getString("direction") == "IN") UserMessage(text, timestamp = at) as Message
                else AssistantMessage(text, timestamp = at)
            }.list()
        return InMemoryConversation(messages = messages, id = id, persistent = true)
    }

    companion object {
        const val HISTORY_LIMIT = 20

        fun conversationId(businessId: UUID, customerId: UUID) = "$businessId:$customerId"

        fun parseId(id: String): Pair<UUID, UUID>? = runCatching {
            val (b, c) = id.split(":")
            UUID.fromString(b) to UUID.fromString(c)
        }.getOrNull()
    }
}
