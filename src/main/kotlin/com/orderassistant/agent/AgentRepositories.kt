package com.orderassistant.agent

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
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue
import java.time.Duration
import java.util.UUID

@Repository
@Profile("!eval")
class ConversationStateRepository(private val jdbc: JdbcClient, private val mapper: ObjectMapper) {

    /** A draft older than [maxAge] is dropped: the customer has moved on. */
    fun load(businessId: UUID, customerId: UUID, maxAge: Duration): ConversationState =
        jdbc.sql(
            """
            SELECT draft::text AS draft, asked FROM conversation_state
            WHERE business_id = :b AND customer_id = :c AND updated_at > now() - make_interval(secs => :age)
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).param("age", maxAge.toSeconds().toDouble())
            .query { rs, _ ->
                ConversationState(
                    draft = rs.getString("draft")?.let { mapper.readValue<CustomerIntent>(it) },
                    asked = rs.getString("asked")?.let { parseAsked(it) },
                )
            }.optional().orElse(ConversationState())

    fun save(businessId: UUID, customerId: UUID, state: ConversationState) {
        jdbc.sql(
            """
            INSERT INTO conversation_state (business_id, customer_id, draft, asked, updated_at)
            VALUES (:b, :c, CAST(:d AS jsonb), :a, now())
            ON CONFLICT (business_id, customer_id) DO UPDATE SET draft = EXCLUDED.draft, asked = EXCLUDED.asked, updated_at = now()
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId)
            .param("d", state.draft?.let { mapper.writeValueAsString(it) })
            .param("a", state.asked?.let { "${it.field}:${it.itemIndex}" }).update()
    }

    fun clear(businessId: UUID, customerId: UUID) = save(businessId, customerId, ConversationState())

    private fun parseAsked(s: String): Asked? {
        val (f, i) = s.split(":").takeIf { it.size == 2 } ?: return null
        return Asked(Field.valueOf(f), i.toInt())
    }
}

@Repository
@Profile("!eval")
class HandoffRepository(private val jdbc: JdbcClient) {
    fun open(businessId: UUID, customerId: UUID, messageLogId: UUID?, reason: String) {
        jdbc.sql("INSERT INTO handoff (id, business_id, customer_id, message_log_id, reason) VALUES (:id, :b, :c, :m, :r)")
            .param("id", UUID.randomUUID()).param("b", businessId).param("c", customerId)
            .param("m", messageLogId).param("r", reason).update()
    }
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
