package com.orderassistant.console

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64

class TokenCipherTest {
    private fun key(fill: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { fill.toByte() })

    @Test
    fun `round trip, and the same token encrypts differently each time`() {
        val cipher = TokenCipher(key(7))
        val a = cipher.encrypt("EAAG-secret-token")
        val b = cipher.encrypt("EAAG-secret-token")
        assertNotEquals(a, b, "random IV per token")
        assertFalse(a.contains("secret"))
        assertEquals("EAAG-secret-token", cipher.decrypt(a))
        assertEquals("EAAG-secret-token", cipher.decrypt(b))
    }

    @Test
    fun `a different key cannot read it, and tampering is detected`() {
        val stored = TokenCipher(key(1)).encrypt("token")
        assertThrows<Exception> { TokenCipher(key(2)).decrypt(stored) }
        val bytes = Base64.getDecoder().decode(stored).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows<Exception> { TokenCipher(key(1)).decrypt(Base64.getEncoder().encodeToString(bytes)) }
    }

    @Test
    fun `no key means nothing can be stored, and a short key is refused`() {
        val none = TokenCipher("")
        assertFalse(none.configured)
        assertThrows<IllegalStateException> { none.encrypt("token") }
        assertThrows<IllegalArgumentException> { TokenCipher(Base64.getEncoder().encodeToString(ByteArray(16))) }
    }
}
