package com.orderassistant.inbox

import org.springframework.context.annotation.Profile
import com.orderassistant.shop.CONFIRMED_STATUSES
import com.orderassistant.sql.likeContains
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** One chat in the inbox list. */
data class ChatSummary(
    val customerId: UUID, val name: String, val phone: String?, val lastText: String?, val lastModality: String,
    val lastDirection: String, val lastAt: Instant, val pausedUntil: Instant?, val openHandoff: String?, val orders: Long,
    val lastSentBy: String? = null,
) {
    val needsReply: Boolean get() = openHandoff != null || pausedUntil?.isAfter(Instant.now()) == true
}

/** The customer at the top of a chat, with what the seller needs to answer. */
data class ChatCustomer(
    val id: UUID, val name: String, val phone: String?, val waUserId: String, val firstSeen: Instant, val tags: List<String>,
    val pausedUntil: Instant?, val lastInboundAt: Instant?, val openHandoff: String?, val openHandoffAt: Instant?,
    val orders: Long, val spentMinor: Long,
) {
    val paused: Boolean get() = pausedUntil?.isAfter(Instant.now()) == true
}

/** One message, with what the bot understood when it was the customer's. */
data class ChatMessage(
    val id: UUID, val direction: String, val modality: String, val text: String?, val transcript: String?, val at: Instant,
    val sentBy: String?, val intent: String?, val route: String?, val products: String?, val missingKind: String?, val missingDetail: String?,
)

data class ChatOrder(val id: UUID, val status: String, val totalMinor: Long, val createdAt: Instant, val items: String)

/**
 * Phase I.4: the seller's inbox. Reads and the take-over switches; sending lives in [SellerReplies].
 * Test-chat customers never show here.
 */
@Repository
@Profile("!eval")
@Transactional
class InboxRepository(private val jdbc: JdbcClient) {

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun chats(businessId: UUID, filter: String, query: String?, now: Instant = Instant.now(), limit: Int = 100): List<ChatSummary> {
        val where = when (filter) {
            NEEDS -> "AND (c.bot_paused_until > :now OR h.reason IS NOT NULL)"
            BOT -> "AND (c.bot_paused_until IS NULL OR c.bot_paused_until <= :now) AND h.reason IS NULL"
            else -> ""
        }
        val search = if (query.isNullOrBlank()) "" else "AND (c.display_name ILIKE :q ESCAPE '\\' OR c.phone ILIKE :q ESCAPE '\\' OR c.wa_user_id ILIKE :q ESCAPE '\\')"
        return jdbc.sql(
            """
            SELECT c.id, coalesce(c.display_name, c.phone, c.wa_user_id) AS name, c.phone, c.bot_paused_until,
                   l.text, l.modality, l.direction, l.sent_at, l.sent_by, h.reason,
                   (SELECT count(*) FROM customer_order o WHERE o.customer_id = c.id AND o.status IN (:confirmed)) AS orders
            FROM customer c
            JOIN LATERAL (SELECT m.text, m.modality, m.direction, m.sent_at, m.sent_by FROM message_log m
                          WHERE m.business_id = c.business_id AND m.customer_id = c.id ORDER BY m.sent_at DESC LIMIT 1) l ON TRUE
            LEFT JOIN LATERAL (SELECT reason FROM handoff WHERE customer_id = c.id AND resolved_at IS NULL ORDER BY created_at DESC LIMIT 1) h ON TRUE
            WHERE c.business_id = :b AND NOT c.is_test $where $search
            ORDER BY l.sent_at DESC LIMIT :n
            """.trimIndent(),
        ).param("b", businessId).param("now", Timestamp.from(now)).param("n", limit).param("confirmed", CONFIRMED_STATUSES)
            .apply { if (!query.isNullOrBlank()) param("q", likeContains(query)) }
            .query { rs, _ ->
                ChatSummary(rs.uuid("id"), rs.getString("name"), rs.getString("phone"), rs.getString("text"), rs.getString("modality"),
                    rs.getString("direction"), rs.instant("sent_at")!!, rs.instant("bot_paused_until"), rs.getString("reason"), rs.getLong("orders"), rs.getString("sent_by"))
            }.list()
    }

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun customer(businessId: UUID, customerId: UUID): ChatCustomer? = jdbc.sql(
        """
        SELECT c.id, coalesce(c.display_name, c.phone, c.wa_user_id) AS name, c.phone, c.wa_user_id, c.created_at, c.tags, c.bot_paused_until,
               (SELECT max(sent_at) FROM message_log m WHERE m.business_id = c.business_id AND m.customer_id = c.id AND m.direction = 'IN') AS last_in,
               h.reason, h.created_at AS handoff_at,
               (SELECT count(*) FROM customer_order o WHERE o.customer_id = c.id AND o.status IN (:confirmed)) AS orders,
               (SELECT coalesce(sum(o.total_minor), 0) FROM customer_order o WHERE o.customer_id = c.id AND o.status IN (:confirmed)) AS spent
        FROM customer c
        LEFT JOIN LATERAL (SELECT reason, created_at FROM handoff WHERE customer_id = c.id AND resolved_at IS NULL ORDER BY created_at DESC LIMIT 1) h ON TRUE
        WHERE c.business_id = :b AND c.id = :c AND NOT c.is_test
        """.trimIndent(),
    ).param("b", businessId).param("c", customerId).param("confirmed", CONFIRMED_STATUSES).query { rs, _ ->
        @Suppress("UNCHECKED_CAST")
        val tags = (rs.getArray("tags")?.array as? Array<String>)?.toList() ?: emptyList()
        ChatCustomer(rs.uuid("id"), rs.getString("name"), rs.getString("phone"), rs.getString("wa_user_id"), rs.instant("created_at")!!, tags,
            rs.instant("bot_paused_until"), rs.instant("last_in"), rs.getString("reason"), rs.instant("handoff_at"), rs.getLong("orders"), rs.getLong("spent"))
    }.optional().orElse(null)

    /** The newest [limit] messages, oldest first. */
    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun messages(businessId: UUID, customerId: UUID, limit: Int = 200): List<ChatMessage> = jdbc.sql(
        """
        SELECT * FROM (
          SELECT m.id, m.direction, m.modality, m.text, a.transcript, m.sent_at, m.sent_by,
                 t.intent, t.route, t.products::text AS products, t.missing_kind, t.missing_detail
          FROM message_log m
          LEFT JOIN conversation_turn t ON t.message_log_id = m.id
          LEFT JOIN LATERAL (SELECT transcript FROM audio_asset WHERE message_log_id = m.id LIMIT 1) a ON TRUE
          WHERE m.business_id = :b AND m.customer_id = :c
          ORDER BY m.sent_at DESC, m.direction DESC LIMIT :n
        ) x ORDER BY sent_at, direction
        """.trimIndent(),
    ).param("b", businessId).param("c", customerId).param("n", limit).query { rs, _ ->
        ChatMessage(rs.uuid("id"), rs.getString("direction"), rs.getString("modality"), rs.getString("text"), rs.getString("transcript"),
            rs.instant("sent_at")!!, rs.getString("sent_by"), rs.getString("intent"), rs.getString("route"), rs.getString("products"),
            rs.getString("missing_kind"), rs.getString("missing_detail"))
    }.list()

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun orders(businessId: UUID, customerId: UUID, limit: Int = 5): List<ChatOrder> = jdbc.sql(
        """
        SELECT o.id, o.status, o.total_minor, o.created_at,
               (SELECT string_agg(i.qty || ' × ' || p.name || coalesce(' ' || nullif(array_to_string(v.option_values, ' '), ''), ''), ', ' ORDER BY p.name)
                FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN product p ON p.id = v.product_id WHERE i.order_id = o.id) AS items
        FROM customer_order o WHERE o.business_id = :b AND o.customer_id = :c ORDER BY o.created_at DESC LIMIT :n
        """.trimIndent(),
    ).param("b", businessId).param("c", customerId).param("n", limit).query { rs, _ ->
        ChatOrder(rs.uuid("id"), rs.getString("status"), rs.getLong("total_minor"), rs.instant("created_at")!!, rs.getString("items") ?: "")
    }.list()

    /** The seller takes the chat: the bot stays quiet for this customer until [until]. */
    @PreAuthorize(CAN_REPLY)
    fun pause(businessId: UUID, customerId: UUID, until: Instant): Boolean =
        jdbc.sql("UPDATE customer SET bot_paused_until = :u WHERE business_id = :b AND id = :c AND NOT is_test")
            .param("u", Timestamp.from(until)).param("b", businessId).param("c", customerId).update() == 1

    /** Back to the bot, now. */
    @PreAuthorize(CAN_REPLY)
    fun resume(businessId: UUID, customerId: UUID): Boolean =
        jdbc.sql("UPDATE customer SET bot_paused_until = NULL WHERE business_id = :b AND id = :c")
            .param("b", businessId).param("c", customerId).update() == 1

    /** Closes this customer's open hand-offs; returns how many. */
    @PreAuthorize(CAN_REPLY)
    fun resolveHandoffs(businessId: UUID, customerId: UUID): Int =
        jdbc.sql("UPDATE handoff SET resolved_at = now() WHERE business_id = :b AND customer_id = :c AND resolved_at IS NULL")
            .param("b", businessId).param("c", customerId).update()

    companion object {
        const val NEEDS = "needs"
        const val BOT = "bot"
        const val ALL = "all"
        const val CAN_READ = "hasAuthority('INSIGHTS_VIEW') and @tenant.owns(#businessId)"
        const val CAN_REPLY = "hasAuthority('CHAT_REPLY') and @tenant.owns(#businessId)"
        /** How long a take-over lasts without a seller reply; each reply starts it again. */
        val TAKEOVER: Duration = Duration.ofHours(24)
    }
}

internal fun ResultSet.uuid(column: String): UUID = getObject(column, UUID::class.java)
internal fun ResultSet.instant(column: String): Instant? = getTimestamp(column)?.toInstant()
