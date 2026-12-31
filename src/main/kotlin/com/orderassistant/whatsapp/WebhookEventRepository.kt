package com.orderassistant.whatsapp

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Repository
import java.util.UUID

data class WebhookEvent(val id: UUID, val payload: String, val attempts: Int)

@Repository
@Profile("!eval")
class WebhookEventRepository(private val jdbc: JdbcClient) {

    fun insert(source: String, payloadJson: String): UUID {
        val id = UUID.randomUUID()
        jdbc.sql("INSERT INTO webhook_event (id, source, payload) VALUES (:id, :source, CAST(:payload AS jsonb))")
            .param("id", id).param("source", source).param("payload", payloadJson).update()
        return id
    }

    /** Oldest pending event. SKIP LOCKED keeps this safe if more than one poller ever runs. */
    fun nextPending(maxAttempts: Int): WebhookEvent? =
        jdbc.sql(
            """
            SELECT id, payload::text AS payload, attempts FROM webhook_event
            WHERE status = 'PENDING' AND attempts < :max
            ORDER BY received_at LIMIT 1 FOR UPDATE SKIP LOCKED
            """.trimIndent(),
        ).param("max", maxAttempts)
            .query { rs, _ -> WebhookEvent(rs.getObject("id", UUID::class.java), rs.getString("payload"), rs.getInt("attempts")) }
            .optional().orElse(null)

    fun markDone(id: UUID) {
        jdbc.sql("UPDATE webhook_event SET status = 'DONE', attempts = attempts + 1, processed_at = now(), last_error = NULL WHERE id = :id")
            .param("id", id).update()
    }

    /** Records a failed attempt; after [maxAttempts] the event is FAILED and left for inspection. */
    fun markAttemptFailed(id: UUID, error: String, maxAttempts: Int) {
        jdbc.sql(
            """
            UPDATE webhook_event
            SET attempts = attempts + 1, last_error = :error,
                status = CASE WHEN attempts + 1 >= :max THEN 'FAILED' ELSE 'PENDING' END
            WHERE id = :id
            """.trimIndent(),
        ).param("id", id).param("error", error.take(2000)).param("max", maxAttempts).update()
    }
}
