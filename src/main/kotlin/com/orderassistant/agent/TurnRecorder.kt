package com.orderassistant.agent

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * One product the customer talked about in a turn, as stored in `conversation_turn.products`: the option values and
 * size as understood (Phase C.1; rows from before it have `colour` instead of `options`).
 */
data class TurnProduct(val code: String?, val mention: String?, val options: List<String>, val size: String?, val qty: Int)

/** What a turn meant, for the seller's insights (Phase I). Built in pure code from the turn's analysis. */
data class TurnRecord(
    val intent: String?,
    val route: Route,
    val confidence: Double?,
    val products: List<TurnProduct>,
    val missingKind: String?,
    val missingDetail: String?,
    val orderId: UUID?,
) {
    companion object {
        /** [analysis] is null for button taps, which have no intent. */
        fun of(route: Route, analysis: TurnAnalysis?, orderId: UUID?): TurnRecord {
            val products = analysis?.intent?.items.orEmpty().map {
                TurnProduct(it.productId, it.mention.takeIf(String::isNotBlank), it.options, it.size, it.qty)
            }
            val (kind, detail) = when (val m = analysis?.missing) {
                null -> null to null
                Missing.Unclear -> "UNCLEAR" to null
                is Missing.Product -> "PRODUCT" to m.mention
                is Missing.Option -> "OPTION" to "${m.productCode}|${m.option}"
                is Missing.Stock -> "STOCK" to (listOf(m.productCode) + m.values).joinToString("|")
                is Missing.FullToday -> "FULL_TODAY" to m.productCode
                is Missing.ServicePlace -> "PLACE" to m.productCode
                is Missing.Slot -> "SLOT" to m.productCode
                is Missing.Detail -> "DETAIL" to "${m.productCode}|${m.name}"
                Missing.Location -> "LOCATION" to null
                Missing.Fulfilment -> "FULFIL" to null
                is Missing.BelowMinimum -> "BELOW_MINIMUM" to m.subtotalMinor.toString()
                is Missing.NotServed -> "NOT_SERVED" to m.place
            }
            return TurnRecord(
                analysis?.intent?.intent?.name, route, analysis?.confidence, products, kind,
                detail ?: analysis?.handOffReason?.takeIf { route == Route.HAND_OFF }, orderId,
            )
        }
    }
}

/**
 * Phase I.1: stores what each bot turn meant, in its own transaction. Callers use [recordSafely]: insights must
 * never make a customer's turn fail. A retried turn (same message) is stored once.
 */
@Repository
@Profile("!eval")
class TurnRecorder(private val jdbc: JdbcClient, private val mapper: ObjectMapper) {

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun record(turn: Turn, record: TurnRecord) {
        jdbc.sql(
            """
            INSERT INTO conversation_turn (id, business_id, customer_id, message_log_id, modality, intent, route,
                                           confidence, products, missing_kind, missing_detail, order_id)
            VALUES (:id, :b, :c, :m, :mod, :intent, :route, :conf, CAST(:products AS jsonb), :kind, :detail, :o)
            ON CONFLICT (message_log_id) WHERE message_log_id IS NOT NULL DO NOTHING
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", turn.business.id).param("c", turn.customer.id)
            .param("m", turn.messageLogId).param("mod", turn.message.modality.name)
            .param("intent", record.intent).param("route", record.route.name).param("conf", record.confidence)
            .param("products", mapper.writeValueAsString(record.products))
            .param("kind", record.missingKind).param("detail", record.missingDetail?.take(200))
            .param("o", record.orderId).update()
    }
}

private val recorderLog = LoggerFactory.getLogger(TurnRecorder::class.java)

/** Records the turn; a failure is logged and never reaches the customer's turn. */
fun TurnRecorder.recordSafely(turn: Turn, record: TurnRecord) {
    try {
        record(turn, record)
    } catch (e: Exception) {
        recorderLog.warn("Turn for message {} not recorded for insights", turn.messageLogId, e)
    }
}
