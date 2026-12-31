package com.orderassistant.intent

import com.embabel.agent.test.unit.FakeOperationContext
import com.embabel.common.ai.model.ByNameModelSelectionCriteria
import com.embabel.agent.test.unit.FakePromptRunner
import com.orderassistant.catalog.Catalog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class IntentExtractorTest {
    private val catalog = Catalog.load(Path.of("eval/catalog.json"))

    @Test
    fun `uses temperature 0, includes catalog and message, never prices`() {
        val context = FakeOperationContext.create()
        val expected = CustomerIntent(
            IntentType.PLACE_ORDER, listOf(RequestedItem("SNK-AIR", "sneakers", listOf("black"), "42", 2)),
            "Madina", "Saturday", emptyList(), 0.9,
        )
        context.expectResponse(expected)

        val result = IntentExtractor("qwen3-8b-8k:latest").extract("pls 2 black sneakers sz 42", catalog, context.ai())

        assertEquals(expected, result)
        val call = (context.promptRunner() as FakePromptRunner).llmInvocations.single()
        assertTrue(call.prompt.contains("pls 2 black sneakers sz 42"))
        assertTrue(call.prompt.contains("SNK-AIR: Air sneakers"))
        assertFalse(call.prompt.contains("350"), "prices must not be in the prompt")
        assertEquals(0.0, call.interaction.llm.temperature!!, 1e-9)
        assertEquals("qwen3-8b-8k:latest", (call.interaction.llm.criteria as ByNameModelSelectionCriteria).name)
    }
}
