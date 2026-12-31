package com.orderassistant.listening

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** P4.1: the listener prompt must not let a silent note be "heard" as the hint's products. */
class OllamaAudioListenerTest {
    @Test
    fun `the prompt has the no-speech rule, uses the hint for spelling only, and gives no example phrase`() {
        val p = OllamaAudioListener.instructions("Products: Maxi dress. Places: Osu.")
        assertTrue(p.contains("reply exactly ${OllamaAudioListener.NO_SPEECH}"), p)
        assertTrue(p.contains("do not use it to fill in anything") && p.contains("Products: Maxi dress"), p)
        assertFalse(Regex("\"[^\"]*\\d[^\"]*\"").containsMatchIn(p), "an example like \"I want 3 ...\" leaks into silent notes")
        assertFalse(OllamaAudioListener.instructions(null).contains("Words that may appear"))
    }
}
