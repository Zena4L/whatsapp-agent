package com.orderassistant.customers

import com.orderassistant.orders.OrderEventRow
import com.orderassistant.sql.instant
import com.orderassistant.sql.uuid
import com.orderassistant.shop.CONFIRMED_STATUSES
import com.orderassistant.sql.VOICE_MODALITIES
import com.orderassistant.sql.likeContains
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Which customers the list shows, by what they bought. */
enum class CustomerKind(val key: String, val label: String) {
    ALL("", "Everyone"),
    ORDERED("ordered", "Ordered"),
    ASKED("asked", "Asked only"),
    REPEAT("repeat", "Repeat buyers");

    companion object {
        fun of(key: String?): CustomerKind = entries.firstOrNull { it.key == key && key.isNotEmpty() } ?: ALL
    }
}

/** When the customer last wrote or was written to. */
enum class LastContact(val key: String, val label: String) {
    ANY("", "Any time"),
    WEEK("7d", "Last 7 days"),
    MONTH("30d", "Last 30 days"),
    OLDER("older", "More than 30 days ago");

    companion object {
        fun of(key: String?): LastContact = entries.firstOrNull { it.key == key && key.isNotEmpty() } ?: ANY
    }
}

data class CustomerFilter(
    val kind: CustomerKind = CustomerKind.ALL, val contact: LastContact = LastContact.ANY, val tag: String? = null, val query: String? = null,
)

data class CustomerRow(
    val id: UUID, val name: String, val phone: String?, val firstSeen: Instant, val lastAt: Instant?, val messages: Long,
    val orders: Long, val spentMinor: Long, val tags: List<String>, val pausedUntil: Instant?, val openHandoff: Boolean,
)

data class CustomerStats(val messages: Long, val voiceNotes: Long, val lastAt: Instant?, val firstOrderAt: Instant?, val lastOrderAt: Instant?)

data class CustomerNote(val id: UUID, val text: String, val seller: String?, val at: Instant)

data class CustomerOrderEvent(val orderId: UUID, val event: OrderEventRow)

data class CustomerHandoff(val reason: String, val at: Instant, val resolvedAt: Instant?)

/**
 * Phase I.6: the seller's customers. Reads under [CAN_READ]; tags and notes need CUSTOMER_EDIT.
 * Test-chat customers never show here.
 */
@Repository
@Profile("!eval")
@Transactional
class CustomersRepository(private val jdbc: JdbcClient) {

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun list(businessId: UUID, f: CustomerFilter, now: Instant = Instant.now(), limit: Int = 300): List<CustomerRow> {
        val sql = StringBuilder(
            """
            SELECT c.id, coalesce(c.display_name, c.phone, c.wa_user_id) AS name, c.phone, c.created_at, c.tags, c.bot_paused_until,
                   m.n AS messages, m.last_at, o.n AS orders, o.spent,
                   EXISTS (SELECT 1 FROM handoff h WHERE h.customer_id = c.id AND h.resolved_at IS NULL) AS open_handoff
            FROM customer c
            LEFT JOIN LATERAL (SELECT count(*) AS n, max(sent_at) AS last_at FROM message_log
                               WHERE business_id = c.business_id AND customer_id = c.id) m ON TRUE
            LEFT JOIN LATERAL (SELECT count(*) AS n, coalesce(sum(total_minor), 0) AS spent FROM customer_order
                               WHERE customer_id = c.id AND status IN (:confirmed)) o ON TRUE
            WHERE c.business_id = :b AND NOT c.is_test
            """.trimIndent(),
        )
        when (f.kind) {
            CustomerKind.ORDERED -> sql.append(" AND o.n >= 1")
            CustomerKind.ASKED -> sql.append(" AND o.n = 0")
            CustomerKind.REPEAT -> sql.append(" AND o.n >= 2")
            CustomerKind.ALL -> {}
        }
        when (f.contact) {
            LastContact.WEEK -> sql.append(" AND m.last_at >= :since")
            LastContact.MONTH -> sql.append(" AND m.last_at >= :since")
            LastContact.OLDER -> sql.append(" AND (m.last_at IS NULL OR m.last_at < :since)")
            LastContact.ANY -> {}
        }
        if (!f.tag.isNullOrBlank()) sql.append(" AND :tag = ANY (c.tags)")
        if (!f.query.isNullOrBlank()) sql.append(" AND (c.display_name ILIKE :q ESCAPE '\\' OR c.phone ILIKE :q ESCAPE '\\' OR c.wa_user_id ILIKE :q ESCAPE '\\')")
        sql.append(" ORDER BY m.last_at DESC NULLS LAST, c.created_at DESC LIMIT :n")

        var spec = jdbc.sql(sql.toString()).param("b", businessId).param("confirmed", CONFIRMED).param("n", limit)
        val days = when (f.contact) { LastContact.WEEK -> 7L; LastContact.MONTH, LastContact.OLDER -> 30L; LastContact.ANY -> null }
        days?.let { spec = spec.param("since", Timestamp.from(now.minus(Duration.ofDays(it)))) }
        if (!f.tag.isNullOrBlank()) spec = spec.param("tag", f.tag)
        if (!f.query.isNullOrBlank()) spec = spec.param("q", likeContains(f.query))
        return spec.query { rs, _ ->
            CustomerRow(rs.uuid("id"), rs.getString("name"), rs.getString("phone"), rs.instant("created_at")!!, rs.instant("last_at"),
                rs.getLong("messages"), rs.getLong("orders"), rs.getLong("spent"), rs.tags(), rs.instant("bot_paused_until"),
                rs.getBoolean("open_handoff"))
        }.list()
    }

    /** Every tag the shop has used, for suggestions and the tag filter. */
    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun shopTags(businessId: UUID): List<String> =
        jdbc.sql("SELECT DISTINCT unnest(tags) AS t FROM customer WHERE business_id = :b AND NOT is_test ORDER BY 1")
            .param("b", businessId).query(String::class.java).list().filterNotNull()

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun stats(businessId: UUID, customerId: UUID): CustomerStats = jdbc.sql(
        """
        SELECT (SELECT count(*) FROM message_log WHERE business_id = :b AND customer_id = :c) AS messages,
               (SELECT count(*) FROM message_log WHERE business_id = :b AND customer_id = :c AND direction = 'IN' AND modality IN (:voice)) AS voice,
               (SELECT max(sent_at) FROM message_log WHERE business_id = :b AND customer_id = :c) AS last_at,
               (SELECT min(created_at) FROM customer_order WHERE business_id = :b AND customer_id = :c AND status IN (:confirmed)) AS first_order,
               (SELECT max(created_at) FROM customer_order WHERE business_id = :b AND customer_id = :c AND status IN (:confirmed)) AS last_order
        """.trimIndent(),
    ).param("b", businessId).param("c", customerId).param("confirmed", CONFIRMED).param("voice", VOICE_MODALITIES).query { rs, _ ->
        CustomerStats(rs.getLong("messages"), rs.getLong("voice"), rs.instant("last_at"), rs.instant("first_order"), rs.instant("last_order"))
    }.single()

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun notes(businessId: UUID, customerId: UUID): List<CustomerNote> = jdbc.sql(
        """
        SELECT n.id, n.text, s.display_name, n.created_at FROM customer_note n LEFT JOIN seller_user s ON s.id = n.seller_user_id
        WHERE n.business_id = :b AND n.customer_id = :c ORDER BY n.created_at DESC
        """.trimIndent(),
    ).param("b", businessId).param("c", customerId).query { rs, _ ->
        CustomerNote(rs.uuid("id"), rs.getString("text"), rs.getString("display_name"), rs.instant("created_at")!!)
    }.list()

    /** Order history for this customer, newest first. */
    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun orderEvents(businessId: UUID, customerId: UUID, limit: Int = 100): List<CustomerOrderEvent> = jdbc.sql(
        """
        SELECT e.order_id, e.from_status, e.to_status, e.actor, e.reason, s.display_name, e.created_at
        FROM order_event e JOIN customer_order o ON o.id = e.order_id LEFT JOIN seller_user s ON s.id = e.seller_user_id
        WHERE e.business_id = :b AND o.customer_id = :c ORDER BY e.created_at DESC, e.id LIMIT :n
        """.trimIndent(),
    ).param("b", businessId).param("c", customerId).param("n", limit).query { rs, _ ->
        CustomerOrderEvent(rs.uuid("order_id"), OrderEventRow(rs.getString("from_status"), rs.getString("to_status"), rs.getString("actor"),
            rs.getString("reason"), rs.getString("display_name"), rs.instant("created_at")!!))
    }.list()

    @PreAuthorize(CAN_READ)
    @Transactional(readOnly = true)
    fun handoffs(businessId: UUID, customerId: UUID, limit: Int = 50): List<CustomerHandoff> = jdbc.sql(
        "SELECT reason, created_at, resolved_at FROM handoff WHERE business_id = :b AND customer_id = :c ORDER BY created_at DESC LIMIT :n",
    ).param("b", businessId).param("c", customerId).param("n", limit).query { rs, _ ->
        CustomerHandoff(rs.getString("reason"), rs.instant("created_at")!!, rs.instant("resolved_at"))
    }.list()

    /** Replaces the customer's tags; false when the customer isn't this shop's. */
    @PreAuthorize(CAN_EDIT)
    fun setTags(businessId: UUID, customerId: UUID, tags: List<String>): Boolean =
        jdbc.sql("UPDATE customer SET tags = :t WHERE business_id = :b AND id = :c AND NOT is_test")
            .param("t", tags.toTypedArray()).param("b", businessId).param("c", customerId).update() == 1

    @PreAuthorize(CAN_EDIT)
    fun addNote(businessId: UUID, customerId: UUID, sellerUserId: UUID, text: String): Boolean =
        jdbc.sql(
            """
            INSERT INTO customer_note (id, business_id, customer_id, seller_user_id, text)
            SELECT :id, :b, c.id, :s, :t FROM customer c WHERE c.business_id = :b AND c.id = :c AND NOT c.is_test
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("c", customerId).param("s", sellerUserId).param("t", text).update() == 1

    @PreAuthorize(CAN_EDIT)
    fun deleteNote(businessId: UUID, customerId: UUID, noteId: UUID): Boolean =
        jdbc.sql("DELETE FROM customer_note WHERE business_id = :b AND customer_id = :c AND id = :n")
            .param("b", businessId).param("c", customerId).param("n", noteId).update() == 1

    /**
     * SEC.8 "Erase this customer" (Act 843): removes what identifies the customer and what they wrote, keeps orders,
     * totals and statuses so the shop's books and insights still add up. The WhatsApp id is replaced by its hash, so
     * it can't be read back; if they message again they start as a new customer. False when not this shop's customer.
     */
    @PreAuthorize(CAN_EDIT)
    fun erase(businessId: UUID, customerId: UUID): Boolean {
        val found = jdbc.sql(
            """
            UPDATE customer SET display_name = 'Erased customer', phone = NULL, tags = '{}',
                   wa_user_id = 'erased:' || encode(sha256(convert_to(wa_user_id, 'UTF8')), 'hex')
            WHERE business_id = :b AND id = :c AND NOT is_test AND wa_user_id NOT LIKE 'erased:%'
            """.trimIndent(),
        ).param("b", businessId).param("c", customerId).update() == 1
        if (!found) return false
        fun run(sql: String) = jdbc.sql(sql.trimIndent()).param("b", businessId).param("c", customerId).update()
        run(
            """
            UPDATE audio_asset SET transcript = NULL, storage_path = NULL
            WHERE business_id = :b AND message_log_id IN (SELECT id FROM message_log WHERE business_id = :b AND customer_id = :c)
            """,
        )
        run("UPDATE message_log SET text = NULL, payload = NULL WHERE business_id = :b AND customer_id = :c")
        run("UPDATE conversation_turn SET products = '[]', missing_detail = NULL WHERE business_id = :b AND customer_id = :c")
        run("DELETE FROM conversation_state WHERE business_id = :b AND customer_id = :c")
        run("DELETE FROM customer_note WHERE business_id = :b AND customer_id = :c")
        run(
            """
            UPDATE customer_order SET delivery_location = NULL, delivery_time_text = NULL, delivery_region = NULL,
                   delivery_lat = NULL, delivery_lng = NULL
            WHERE business_id = :b AND customer_id = :c
            """,
        )
        run(
            """
            UPDATE order_item SET details = '[]'
            WHERE business_id = :b AND order_id IN (SELECT id FROM customer_order WHERE business_id = :b AND customer_id = :c)
            """,
        )
        run(
            """
            UPDATE payment SET raw = NULL
            WHERE business_id = :b AND order_id IN (SELECT id FROM customer_order WHERE business_id = :b AND customer_id = :c)
            """,
        )
        return true
    }

    companion object {
        const val CAN_READ = "hasAuthority('INSIGHTS_VIEW') and @tenant.owns(#businessId)"
        const val CAN_EDIT = "hasAuthority('CUSTOMER_EDIT') and @tenant.owns(#businessId)"
        /** Orders that count as bought (the customer confirmed and nobody cancelled). */
        val CONFIRMED = CONFIRMED_STATUSES
        const val NOTE_MAX = 2000
    }
}


@Suppress("UNCHECKED_CAST")
private fun ResultSet.tags(): List<String> = (getArray("tags")?.array as? Array<String>)?.toList() ?: emptyList()
