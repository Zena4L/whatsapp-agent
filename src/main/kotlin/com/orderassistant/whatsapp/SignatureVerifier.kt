package com.orderassistant.whatsapp

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * P2.3: checks Meta's X-Hub-Signature-256 header ("sha256=" + hex HMAC-SHA256 of the raw body, keyed with the app secret).
 * Fails closed: with no app secret configured, nothing is valid.
 */
class SignatureVerifier(private val appSecret: String) {

    fun isValid(rawBody: ByteArray, header: String?): Boolean {
        if (appSecret.isBlank() || header == null || !header.startsWith(PREFIX)) return false
        val expected = sign(rawBody)
        return MessageDigest.isEqual(expected.toByteArray(), header.removePrefix(PREFIX).lowercase().toByteArray())
    }

    fun sign(rawBody: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(appSecret.toByteArray(), "HmacSHA256")) }
        return mac.doFinal(rawBody).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val PREFIX = "sha256="
        const val HEADER = "X-Hub-Signature-256"
    }
}
