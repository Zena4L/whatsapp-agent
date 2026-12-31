# LLM calls, structured output, thinking, guardrails, cost

Doc root `D/` = `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-docs/src/main/asciidoc/`

## PromptRunner (`D/reference/types/page.adoc`)

Get one from `context.ai()` (`OperationContext`) or an injected `Ai`:
`withDefaultLlm()`, `withLlm(LlmOptions)`, `withLlm("model-name")`, `withLlmByRole("best")` (`D/reference/llms/page.adoc`).

| Method | Behaviour |
|---|---|
| `createObject(prompt, X::class.java)` / `createObject<X>(prompt)` | Typed. Throws on failure, which retries, then replans |
| `createObjectIfPossible(prompt, X::class.java)` | null on failure (may replan) |
| `generateText(prompt)` | String |
| `creating(X::class.java).withExample("desc", X(...)).fromPrompt(p)` | few-shot typed examples |
| `rendering("tpl").respondWithSystemPrompt(conversation, model)` | chat reply as `AssistantMessage` |
| `rendering("tpl").respond(conversation, model) { err -> AssistantMessage("...") }` | the same, but never throws |
| `respond(conversation.messages)` | reply from the message list (after `withSystemPrompt("...")`) |
| `withReference(llmReference)` / `withReferences(list)` | RAG, assets |
| `withToolObject(obj)`, `withTool(tool)`, `withToolGroup(...)` | tools |
| `withPromptContributor(pc)` | extra context |
| `withImage(AgentImage)` / `withDocument(AgentDocument)` | multimodal |
| `withGuardRails(vararg)` | guardrails |
| `withGenerateExamples(Boolean)` | toggles auto-generated schema examples |
| `withMaxToolIterations(n)` | per-call tool loop cap |
| `thinking()` | returns `ThinkingResponse<T>` |
| `evaluateCondition(condition, context)` | boolean |

Validation: JSR-380 annotations (Kotlin: `@field:`) are checked after deserialization. On failure there is one
corrective retry, then `InvalidLlmReturnTypeException` (which replans unless caught). Custom constraint validators
can be Spring `@Component`s.

## Structured extraction recipe for P1.4 (*sketch*, from documented APIs)

```kotlin
enum class IntentType { ORDER, QUESTION, CHANGE, STATUS, OTHER }
data class RequestedItem(val product: String, val variant: String?, val size: String?, val qty: Int)
data class CustomerIntent(
    val intent: IntentType,
    val items: List<RequestedItem>,
    val deliveryLocation: String?,
    val deliveryTime: String?,
    val selfRatedConfidence: Double,
)

val intent: CustomerIntent = context.ai()
    .withLlm(LlmOptions.withLlmForRole("cheapest").withTemperature(0.0))
    .withGenerateExamples(false)          // optional: keep prompts short for small models
    .creating(CustomerIntent::class.java)
    .withExample("two red dresses, medium", CustomerIntent(IntentType.ORDER,
        listOf(RequestedItem("Dress", "red", "M", 2)), null, null, 0.9))
    .fromPrompt(prompt)
```

Notes:
- Native JSON-schema enforcement (`LlmOptions...withNativeStructuredOutput(NativeStructuredOutputMode.ENABLED)`)
  is documented for **OpenAI-compatible** providers. Ollama in Embabel uses Spring AI's `OllamaChatModel` *(source)*,
  and native support there is undocumented. Expect prompt-based schema extraction plus Embabel binding and retry (see gaps).
- Kotlin `T?` without a default is "required but nullable" in the schema. `T? = null` is optional.
  `List<T>?`, nested lists, nullable enums and shared nullable types fall back from the native path.
- `@EnumAsOneOf` with `@JsonPropertyDescription` per constant gives per-value descriptions (prompt path).

## Thinking (`D/reference/thinking/page.adoc`)

- `runner.thinking().createObject(prompt, X::class.java)` returns `ThinkingResponse<X>` (`result`, `thinkingBlocks`).
  `createObjectIfPossible` keeps the thinking blocks when there is no result.
- `Thinking.withIncludedTags("analysis")`, `withExcludedTags(...)`, `withExtraction()`, `withTokenBudget(n)`,
  `.withInjectSystemPrompt(false)`.
- `LlmOptions.withThinking(Thinking)`, `LlmOptions.withoutThinking()`, `withReasoningEffort(ReasoningEffort.LOW)`
  (`NONE`..`MAX`; per-role config `embabel.models.roles.<role>.<provider>.reasoning-effort`). Reasoning effort is
  "Ignored" for providers other than OpenAI, Anthropic and Google.
- **Ollama:** "the `thinking` field in the response is not yet extracted. Thinking blocks will be empty". *(source)*
  Default (no `Thinking`) is `think=false`. A budget gives `think=true`. `withExtraction()` omits `think` (the model
  default, which suits `<think>`-tag models). `withoutThinking()` (Thinking.NONE) also appears to omit `think`, so
  avoid it on Ollama until verified.
- PLAN P3.7 "thinking on only for retries": call the retry with
  `LlmOptions.withLlmForRole("best").withThinking(Thinking.withTokenBudget(2048))`. This sends `think=true` to Ollama,
  and you will not get the reasoning text back.

## Guardrails (`D/reference/guardrails/page.adoc`, interfaces *(source)*)

```kotlin
interface GuardRail { val name: String; val description: String
    fun validate(input: String, blackboard: Blackboard): ValidationResult }

interface UserInputGuardRail : GuardRail {
    fun combineMessages(userMessages: List<UserMessage>): String          // default: join with "\n"
    fun validate(userMessages: List<UserMessage>, blackboard: Blackboard): ValidationResult
    fun validate(content: MultimodalContent, blackboard: Blackboard): ValidationResult
}

interface AssistantMessageGuardRail : GuardRail {
    fun validate(response: ThinkingResponse<*>, blackboard: Blackboard): ValidationResult   // abstract
    fun validate(message: AssistantMessage, blackboard: Blackboard): ValidationResult       // default -> validate(content)
}
```

(`GuardRail` base is paraphrased from the comments in the interfaces: "Base string validation inherited from GuardRail".)

- `ValidationResult(isValid: Boolean, errors: List<ValidationError>)`, `ValidationError(code, message, ValidationSeverity.X)`,
  `ValidationResult.VALID`. Errors are logged at their severity level.
- `CRITICAL` on a user-input guardrail throws `GuardRailViolationException` and the LLM call never happens. With
  `thinking()`, the exception is wrapped in the `ThinkingResponse`. `createObjectIfPossible` completes without an object.
- In multi-turn calls, each `UserInputGuardRail` receives the full list of `UserMessage`s (via `combineMessages`).
  A chat guardrail therefore sees the whole history, not just the latest message. Override `validate(userMessages, bb)`
  to check only `userMessages.last()`.
- Global guardrails run first, then per-call ones. They are de-duplicated by class.
- Off-topic policy for this repo (P3.6): the input guardrail detects general-assistant requests. Catch
  `GuardRailViolationException` in the action and send a fixed redirect reply. The output check "no price/total not
  produced by the pricing service, no paid claim without a payment record" is safest as a code check on the final
  `AssistantMessage` before `sendMessage`, in addition to an `AssistantMessageGuardRail`.

## Cost tracking (`D/reference/cost-tracking/page.adoc`)

- `LlmInvocationEvent` / `EmbeddingInvocationEvent`: `invocation.llmMetadata` (name, provider), `invocation.usage`
  (`completionTokens` includes thinking; `billableUsage.thinkingTokens`), `invocation.cost()`, `costKnown`,
  `costEstimated`, `interactionId`, `reply` (not in `toString`), `iteration`, `agentProcess`.
- Implement `AgenticEventListener.onProcessEvent(event: AgentProcessEvent)`. Use thread-safe accumulators.
- Hard cap per run: `EarlyTerminationPolicy` / `Budget` (`D/reference/agent-process/page.adoc`, not read by this skill).
  `Chatbot.createSession(..., budget)` takes a `Budget` *(source)*.
- Ollama is `ALL_YOU_CAN_EAT`, so `cost()` is 0. Log `usage` and wall-clock latency per stage for the P1.5 eval instead.

## Choosing models (`D/reference/llms/page.adoc`)

- Return-type complexity is a good proxy for the model quality you need. Small models struggle with deep nesting.
- Break flows into small action steps with focused prompts and few tools, so a smaller model can handle each one.
- Small-model quirks (blank replies after tool calls, approximate tool names) are handled by the
  `toolloop.empty-response` and `tool-not-found` settings (see `setup-and-config.md`).
