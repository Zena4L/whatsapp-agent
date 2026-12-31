package com.orderassistant.sql

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** Message modalities that are a customer's voice (a recorded note or a forwarded audio file). */
val VOICE_MODALITIES = setOf("VOICE_NOTE", "AUDIO")

fun isVoice(modality: String?): Boolean = modality in VOICE_MODALITIES

/**
 * A "contains" pattern for ILIKE ... ESCAPE '\': the seller's search text matched literally, so "%" or "_" in the
 * search box don't act as wildcards (searching "_" matched every customer).
 */
fun likeContains(text: String): String = "%" + likeEscape(text.trim()) + "%"

/** As [likeContains], anchored at the start. */
fun likePrefix(text: String): String = likeEscape(text.trim()) + "%"

private fun likeEscape(s: String): String = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

fun ResultSet.uuid(column: String): UUID = getObject(column, UUID::class.java)
fun ResultSet.instant(column: String): Instant? = getTimestamp(column)?.toInstant()

/** A TEXT[] column as a list (empty for NULL). */
fun ResultSet.strings(column: String): List<String> =
    (getArray(column)?.array as? Array<*>)?.mapNotNull { it as? String } ?: emptyList()

/**
 * SQL for a variant's option values as " Black 42" (with a leading space, empty without options), for the short
 * "2 × Air sneakers Black 42" item lists. [alias] is the variant's table alias.
 */
fun optionsSuffixSql(alias: String = "v"): String = "coalesce(' ' || nullif(array_to_string($alias.option_values, ' '), ''), '')"
