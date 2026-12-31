package com.orderassistant.agent

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** Agent settings (app.agent.*). Model names live in embabel.models.roles; these name the roles (P3.7). */
@ConfigurationProperties("app.agent")
data class AgentProperties(
    /** Reply with the Embabel agent. When false, the Gate 2 echo or the logging handler is used. */
    val enabled: Boolean = false,
    /** Role for reading orders out of messages. */
    val extractorRole: String = "cheapest",
    /** Role for writing answers to product questions. */
    val answerRole: String = "best",
    /** Retry an unclear message once with model thinking on (P3.7: off by default, on only for retries). */
    val thinkOnRetry: Boolean = true,
    val thinkingBudget: Int = 1024,
    /** A half-finished order is forgotten after this long. */
    val draftMaxAge: Duration = Duration.ofHours(24),
    /** Recent messages shown to the LLM for context. */
    val historyMessages: Int = 8,
)
