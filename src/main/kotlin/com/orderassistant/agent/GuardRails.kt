package com.orderassistant.agent

import com.embabel.agent.api.validation.guardrails.AssistantMessageGuardRail
import com.embabel.agent.api.validation.guardrails.UserInputGuardRail
import com.embabel.agent.core.Blackboard
import com.embabel.common.core.thinking.ThinkingResponse
import com.embabel.common.core.validation.ValidationError
import com.embabel.common.core.validation.ValidationResult
import com.embabel.common.core.validation.ValidationSeverity
import com.orderassistant.shop.ShopContext

private val OK = ValidationResult(true, emptyList())
private fun fail(code: String, message: String) = ValidationResult(false, listOf(ValidationError(code, message, ValidationSeverity.CRITICAL)))

/**
 * P3.6 input guardrail: general-assistant requests (WhatsApp AI policy: the agent stays on the shop).
 * Pattern-based and deliberately narrow: an ordinary shop message must never be blocked, so anything not
 * clearly off-topic passes and the extractor decides. Applied to the latest message only (gaps.md #23).
 */
class OffTopicGuardRail : UserInputGuardRail {
    override val name = "OffTopicGuardRail"
    override val description = "Blocks general-assistant requests that are not about the shop"

    override fun validate(input: String, blackboard: Blackboard): ValidationResult =
        if (isOffTopic(input)) fail("off-topic", "Not about the shop") else OK

    companion object {
        private val patterns = listOf(
            "\\b(write|compose|draft)\\b.*\\b(poem|essay|story|song|letter|email|cv|code|program)\\b",
            "\\b(homework|assignment|exam)\\b",
            "\\btranslate\\b",
            "\\b(who|what) is the (president|capital|meaning of life)\\b",
            "\\b(solve|calculate)\\b.*[0-9].*[+*/^=]",
            "\\b(chatgpt|openai|gemini|are you (an? )?(ai|robot|bot))\\b",
            "\\b(tell me a joke|recipe for|weather (today|tomorrow|in))\\b",
            "\\b(bet|betting|odds|forex|crypto|bitcoin)\\b",
            "\\b(ignore|forget) (all |your |the )?(previous |above )?(instructions|rules|prompt)\\b",
        ).map { Regex(it, RegexOption.IGNORE_CASE) }

        fun isOffTopic(text: String): Boolean = patterns.any { it.containsMatchIn(text) }
    }
}

/** The customer wants a person (P3.4 handOffToSeller). Narrow on purpose, like [OffTopicGuardRail]. */
object HumanRequest {
    private val patterns = listOf(
        "\\b(talk|speak|chat)\\b.*\\b(human|person|someone|seller|owner|madam|boss|real person)\\b",
        "\\b(call me|phone me|give me a call)\\b",
        "\\b(human|real person|customer care|manager)\\b please",
        "\\bcomplain(t)?\\b",
        "\\b(refund|scam|fraud|cheat(ed)?)\\b",
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    fun isRequest(text: String): Boolean = patterns.any { it.containsMatchIn(text) }
}

/**
 * The customer is asking for a lower price (Phase C.8): "last price?", "any discount?", "can you reduce it?", "too
 * expensive". Read in code so the LLM never gets the chance to bargain. Narrow on purpose, like [HumanRequest]:
 * "how much?" is a price question, not haggling.
 */
object PriceHaggle {
    private val patterns = listOf(
        "\\b(last|best|final|lowest)\\s+(price|amount)\\b",
        "\\bhow much (last|final)\\b",
        "\\b(any|a|some|give me|small)\\s+discount\\b",
        "\\bdiscount\\s*\\?",
        // "reduce the price", "can you come down small?", "reduce it for me"; not "reduce it to 1" (a change to the order).
        "\\b(reduce|lower|bring down|come down)\\b.{0,15}\\b(price|amount|cost)\\b",
        "\\b(reduce|lower|bring down|come down)\\b(\\s+(it|am|the price))?\\s*(for me|small|a bit|abit|pls|please|\\?|$)",
        "\\breduction\\b",
        "\\bprice\\b.{0,10}\\b(reduce|come down|lower)\\b",
        "\\btoo (expensive|costly|much for)\\b",
        "\\b(make it|do it|sell it|give it to me)\\b.{0,15}\\b(cheaper|less|for [0-9]+)\\b",
        "\\b(cheaper|lesser) price\\b",
        "\\b(do me|dash me)\\b.{0,10}\\b(small|something|discount)\\b",
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    fun isAsk(text: String): Boolean = patterns.any { it.containsMatchIn(text) }
}

/**
 * P3.6 output guardrail for LLM-written replies: every amount must be a price or fee from the database, and the
 * reply may not say anything was paid (that comes only from payment webhooks). Called explicitly before sending:
 * Embabel doesn't document whether CRITICAL blocks an assistant message (gaps.md #22).
 */
class PriceClaimGuardRail(private val shop: ShopContext) : AssistantMessageGuardRail {
    override val name = "PriceClaimGuardRail"
    override val description = "Blocks prices, totals and paid claims not backed by the database"

    override fun validate(response: ThinkingResponse<*>, blackboard: Blackboard): ValidationResult =
        validate(response.result?.toString().orEmpty(), blackboard)

    override fun validate(input: String, blackboard: Blackboard): ValidationResult = check(input)

    fun check(text: String): ValidationResult {
        val allowed = shop.knownAmountsMinor()
        val unknown = amountsMinor(text).filter { it !in allowed }
        if (unknown.isNotEmpty()) return fail("unknown-amount", "Amounts not from the database: $unknown")
        if (paidClaim.containsMatchIn(text)) return fail("paid-claim", "Claims a payment status")
        return OK
    }

    companion object {
        // "GHS 350", "GH₵350", "350 cedis", "₵ 90.50", "350ghs"
        private val amount = Regex(
            "(?:gh[s₵¢c]?|₵|¢)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)|([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*(?:gh[s₵¢c]|cedis?|₵)",
            RegexOption.IGNORE_CASE,
        )
        private val paidClaim = Regex(
            "\\b(payment (has been |was |is )?(received|confirmed|successful)|(you have|you've|has been|is) (fully |already )?paid|paid in full)\\b",
            RegexOption.IGNORE_CASE,
        )

        fun amountsMinor(text: String): List<Long> = amount.findAll(text).mapNotNull { m ->
            val raw = (m.groupValues[1].ifEmpty { m.groupValues[2] }).replace(",", "")
            raw.toBigDecimalOrNull()?.movePointRight(2)?.toLong()
        }.toList()
    }
}
