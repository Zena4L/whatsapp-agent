package com.orderassistant.agent

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AffirmativeTest {
    @Test
    fun `typed or spoken yes confirms, punctuation ignored`() {
        listOf("yes", "Yes, please.", "Okay, confirm!", "yes 👍", "YES CONFIRM", "aane", "go ahead", "  ok  ").forEach {
            assertTrue(AgentRunner.isAffirmative(it), it)
        }
    }

    @Test
    fun `anything more than a yes is read as a message`() {
        listOf("yes but in red", "no", "ok what about size 40", "yesterday", "").forEach {
            assertFalse(AgentRunner.isAffirmative(it), it)
        }
    }
}
