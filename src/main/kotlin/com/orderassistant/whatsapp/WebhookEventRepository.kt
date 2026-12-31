package com.orderassistant.whatsapp

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Repository
import com.orderassistant.security.PlatformDb
import java.time.Duration
import java.util.UUID

data class WebhookEvent(val id: UUID, val payload: String, val attempts: Int)

/** The webhook queue holds deliveries for every shop, so all of it runs on the platform role (Phase SEC). */
@Repository
@Profile("!eval")
class WebhookEventRepository(private val jdbc: JdbcClient, private val platform: PlatformDb) {

    fun insert(source: String, payloadJson: String): UUID = platform.run {
        val id = UUID.randomUUID()
        jdbc.sql("INSERT INTO webhook_event (id, source, payload) VALUES (:id, :source, CAST(:payload AS jsonb))")
            .param("id", id).param("source", source).param("payload", payloadJson).update()
        id
    }

    /**
     * Claims the oldest event that is due: sets a lease so no other worker takes it until the lease ends.
     * The claim is a single UPDATE, so it holds after the statement commits (unlike a bare SELECT ... FOR UPDATE).
     * An expired lease means the previous worker died mid-event; the event is taken over. The attempt is counted here,
     * so an event that crashes its worker every time still runs out of attempts instead of looping forever.
     */
    fun claimNext(maxAttempts: Int, lease: Duration): WebhookEvent? = platform.run {
        jdbc.sql(
            """
            UPDATE webhook_event SET locked_until = now() + make_interval(secs => :lease), attempts = attempts + 1
            WHERE id = (
                SELECT id FROM webhook_event
                WHERE status = 'PENDING' AND attempts < :max AND next_attempt_at <= now()
                  AND (locked_until IS NULL OR locked_until < now())
                ORDER BY received_at LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            RETURNING id, payload::text AS payload, attempts
            """.trimIndent(),
        ).param("max", maxAttempts).param("lease", lease.toMillis() / 1000.0)
            .query { rs, _ -> WebhookEvent(rs.getObject("id", UUID::class.java), rs.getString("payload"), rs.getInt("attempts")) }
            .optional().orElse(null)
    }

    fun markDone(id: UUID) = platform.run {
        jdbc.sql(
            """
            UPDATE webhook_event
            SET status = 'DONE', processed_at = now(), last_error = NULL, locked_until = NULL
            WHERE id = :id
            """.trimIndent(),
        ).param("id", id).update()
        Unit
    }

    /**
     * Records a failed attempt (already counted by [claimNext]) and schedules the next one after [backoff] x 2^(attempts before it).
     * Returns true when this was the last attempt and the event is now FAILED.
     */
    fun markAttemptFailed(id: UUID, error: String, maxAttempts: Int, backoff: Duration): Boolean = platform.run {
        jdbc.sql(
            """
            UPDATE webhook_event
            SET last_error = :error, locked_until = NULL,
                next_attempt_at = now() + make_interval(secs => :backoff * power(2, greatest(attempts - 1, 0))),
                status = CASE WHEN attempts >= :max THEN 'FAILED' ELSE 'PENDING' END
            WHERE id = :id
            RETURNING status
            """.trimIndent(),
        ).param("id", id).param("error", error.take(2000)).param("max", maxAttempts)
            .param("backoff", backoff.toMillis() / 1000.0)
            .query(String::class.java).single() == "FAILED"
    }
}
