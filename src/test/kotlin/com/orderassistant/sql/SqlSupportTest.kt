package com.orderassistant.sql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SqlSupportTest {
    @Test
    fun `search text is matched literally, wildcards escaped`() {
        assertEquals("%ama%", likeContains("  ama "))
        assertEquals("%50\\%%", likeContains("50%"))
        assertEquals("%\\_%", likeContains("_"))
        assertEquals("%a\\\\b%", likeContains("a\\b"))
        assertEquals("024\\_%", likePrefix("024_"))
    }

    @Test
    fun `voice covers recorded notes and forwarded audio`() {
        assertTrue(isVoice("VOICE_NOTE"))
        assertTrue(isVoice("AUDIO"))
        assertFalse(isVoice("TEXT"))
        assertFalse(isVoice(null))
    }
}
