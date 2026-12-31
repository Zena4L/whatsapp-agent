package com.orderassistant.whatsapp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SignatureVerifierTest {
    private val verifier = SignatureVerifier("secret")
    private val body = """{"hello":"world"}""".toByteArray()

    @Test
    fun `known HMAC value`() {
        // echo -n '{"hello":"world"}' | openssl dgst -sha256 -hmac secret
        assertEquals("2677ad3e7c090b2fa2c0fb13020d66d5420879b8316eb356a2d60fb9073bc778", verifier.sign(body))
        assertTrue(verifier.isValid(body, "sha256=" + verifier.sign(body)))
        assertTrue(verifier.isValid(body, "sha256=" + verifier.sign(body).uppercase()))
    }

    @Test
    fun `rejects tampering, wrong prefix, missing header and blank secret`() {
        val sig = "sha256=" + verifier.sign(body)
        assertFalse(verifier.isValid("""{"hello":"there"}""".toByteArray(), sig))
        assertFalse(verifier.isValid(body, sig.removePrefix("sha256=")))
        assertFalse(verifier.isValid(body, null))
        assertFalse(SignatureVerifier("").isValid(body, sig))
    }
}
