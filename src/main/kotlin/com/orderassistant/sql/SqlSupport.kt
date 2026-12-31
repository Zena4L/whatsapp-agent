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
