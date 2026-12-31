package com.orderassistant.console

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM for sellers' WhatsApp access tokens at rest (Phase S, G1). Stored form: base64(iv || ciphertext+tag).
 * The key comes from APP_ENCRYPTION_KEY and never from the database.
 */
class TokenCipher(base64Key: String) {
    private val key: SecretKeySpec? = base64Key.trim().takeIf { it.isNotEmpty() }?.let {
        val bytes = Base64.getDecoder().decode(it)
        require(bytes.size == 32) { "APP_ENCRYPTION_KEY must be base64 of 32 bytes (got ${bytes.size})" }
        SecretKeySpec(bytes, "AES")
    }
    private val random = SecureRandom()

    val configured: Boolean get() = key != null

    fun encrypt(plain: String): String {
        val k = checkNotNull(key) { "APP_ENCRYPTION_KEY is not set: cannot store a WhatsApp token" }
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(TAG_BITS, iv)) }
        return Base64.getEncoder().encodeToString(iv + cipher.doFinal(plain.toByteArray()))
    }

    fun decrypt(stored: String): String {
        val k = checkNotNull(key) { "APP_ENCRYPTION_KEY is not set: cannot read a stored WhatsApp token" }
        val bytes = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
        }
        return String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
