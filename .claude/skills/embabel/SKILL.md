---
name: embabel
description: Embabel Agent framework (JVM/Kotlin, pinned to v1.5.6) reference for this repo. Use when writing, reviewing or debugging any Embabel agent, @EmbabelComponent/@Agent/@Action, @Cost, the AgentProcessChatbot / ChatSession / conversation persistence, createObject structured extraction, ToolishRag + PropertyFilter RAG, UserInputGuardRail / AssistantMessageGuardRail, LLM roles and Ollama config in application.yml, thinking control, cost tracking, Embabel tests (FakeOperationContext, EmbabelMockitoIntegrationTest), or audio transcription via embabel-agent-capabilities.
---

# Embabel Agent 1.5.6 for the WhatsApp order assistant

Ground rules for using this skill:

- **Version pinned: `com.embabel.agent` 1.5.6.** Everything here comes from the official docs at tag v1.5.6,
  or from reading the v1.5.6 source where the docs are silent (marked *(source)*). Snippets marked
  *(sketch)* are composed for this project from the documented APIs and are not copied from the docs.
- **Do not invent APIs.** If something is not here or in `references/`, check the doc page cited, or
  `gh api repos/embabel/embabel-agent/contents/<path>?ref=v1.5.6`. If it is still unclear, add it to
  `references/gaps.md` and say so. Do not guess.
- Doc root (shortened to `D/` below): `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-docs/src/main/asciidoc/`
- Source root (shortened to `S/`): `https://github.com/embabel/embabel-agent/blob/v1.5.6/`

References, for longer material:

| File | Covers |
|---|---|
| `references/setup-and-config.md` | Maven coordinates and versions, all `application.yml` keys used here (models, roles, Ollama, tool loop, templates, guardrails, persistence, chat store) |
| `references/chatbots-and-chat-store.md` | Chatbot internals, session lifecycle, conversation persistence, embabel-chat-store, OutputChannel |
| `references/rag.md` | ToolishRag options, filters, stores, pgvector choices, ingestion |
| `references/llm-calls.md` | PromptRunner, createObject, validation, templates, thinking, guardrails, cost tracking |
| `references/testing.md` | FakeOperationContext/FakePromptRunner, EmbabelMockitoIntegrationTest, AgentMetadataReader tests |
| `references/capabilities-audio.md` | embabel-agent-capabilities `Transcription` (Fornax4j) |
| `references/gaps.md` | **Everything unverified or missing.** Read it before relying on an edge case. |

---

## 1. Chatbots: Chatbot, ChatSession, AgentProcessChatbot

Source: `D/reference/chatbots/page.adoc`

An Embabel chatbot is a **long-lived `AgentProcess`** that pauses between user messages. Each
`UserMessage` is added to the `Conversation` and the blackboard, the planner picks an action, then the
process pauses again. **Utility AI is the recommended planner for chatbots.** Chatbots usually have no goal.

```kotlin
interface Chatbot {
    fun createSession(
        user: User?,
        outputChannel: OutputChannel,
        contextId: String? = null,
        conversationId: String? = null,
    ): ChatSession
    fun findSession(conversationId: String): ChatSession?
}

interface ChatSession {
    val outputChannel: OutputChannel
    val user: User?
    val conversation: Conversation
    val processId: String?
    fun onUserMessage(userMessage: UserMessage)
    fun isFinished(): Boolean
}
```

*(source)* At v1.5.6 `createSession` also has an overload with a trailing `budget: Budget?`, and
`ChatSession` has `onTrigger(trigger: ChatTrigger)` (`S/embabel-agent-api/src/main/kotlin/com/embabel/chat/Chatbot.kt`).

**Bean with persisted conversations** (the docs show `utilityFromPlatform(platform, InMemoryConversationFactory(), Verbosity())`
and `conversationFactoryProvider.getFactory(ConversationStoreType.STORED)` separately; the combination is
valid per the v1.5.6 signature `utilityFromPlatform(agentPlatform, conversationFactory, verbosity, listenerProvider)` *(source)*):

```kotlin
@Configuration
class ChatConfiguration {
    @Bean
    fun chatbot(
        agentPlatform: AgentPlatform,
        conversationFactoryProvider: ConversationFactoryProvider,
    ): Chatbot = AgentProcessChatbot.utilityFromPlatform(
        agentPlatform,
        conversationFactoryProvider.getFactory(ConversationStoreType.STORED),
    )
}
```

`utilityFromPlatform` discovers every `@Action` from every `@EmbabelComponent` on the platform. The
platform must have loaded all its actions before you create a session.

**contextId vs conversationId** (this repo: `contextId = businessId`, `conversationId = businessId:customerId`):

- `contextId` pre-populates the session's blackboard from the platform's saved context; changes "can be
  persisted back to the context" and are restored next time.
- `conversationId`: if a conversation with that ID exists in storage it is loaded with its messages;
  otherwise a new conversation is created with that ID.

```kotlin
// (sketch) one inbound WhatsApp message, already normalized
val session = chatbot.createSession(
    SimpleUser(id = customerId, displayName = name, username = waId, email = null),
    whatsAppOutputChannel,              // your OutputChannel, see references/chatbots-and-chat-store.md
    contextId = businessId,
    conversationId = "$businessId:$customerId",
)
session.onUserMessage(UserMessage(normalized.text))  // reply goes to the outputChannel
```

Pitfalls (details in `references/chatbots-and-chat-store.md` and `references/gaps.md`):

- *(source)* `findSession(id)` looks up the **agent process id** (a generated name), not your
  conversationId. Keep your own `conversationKey -> ChatSession` map, or call `createSession` again
  with the same conversationId (the history reloads; blackboard objects other than the conversation do not).
- *(source)* `onUserMessage` runs the agent process synchronously on the calling thread. Call it from your
  async worker, never from the webhook request thread.
- Persisting to Postgres needs embabel-chat-store **0.7.0-SNAPSHOT** (main); release 0.6.0 is graph-DB only.
  The chat store also says session IDs should be opaque UUIDv7; `businessId:customerId` breaks its
  `SessionOrder.CREATED` ordering. See gaps.
- A business-wide `contextId` shares saved blackboard state across that business's customers. Never put
  customer-specific objects in it.

## 2. Actions: @EmbabelComponent, @Agent, @Action, triggers, canRerun

Sources: `D/reference/annotations/page.adoc`, `D/reference/planners/page.adoc`, `D/reference/chatbots/page.adoc`

- `@EmbabelComponent`: contributes actions/goals/conditions to the platform (used with Utility). Spring bean.
- `@Agent(description = ...)`: a self-contained agent. Spring bean. Not used by `utilityFromPlatform` flows here.
- `@Action` attributes: `description`, `pre`, `post`, `canRerun` (default false), `readOnly`,
  `clearBlackboard`, `cost`/`value` (0..1, default 0), `costMethod`/`valueMethod`, `trigger`,
  `outputBinding`, `delayMs`.
- `trigger = X::class`: fires only when `X` is the **last object added** to the blackboard.
- `canRerun = true`: required for chat handlers, which run once per message.
- Parameters: domain objects come from the blackboard (nullable means optional). Infrastructure types are
  `OperationContext`, `ActionContext`/`ExecutingOperationContext` (adds `sendMessage`, subprocesses), and `Ai`.
  `Conversation` is injected from the blackboard. Use the least specific context type.
- Returning `null` triggers replanning. Return a `SomeOf` type, or a sealed supertype, to route.

```kotlin
@EmbabelComponent
class ChatActions(
    searchOperations: SearchOperations,
    private val properties: RagbotProperties,
) {
    private val toolishRag = ToolishRag("sources", "Sources for answering user questions", searchOperations)

    @Action(canRerun = true, trigger = UserMessage::class)
    fun respond(conversation: Conversation, context: ActionContext) {
        val assistantMessage = context.ai()
            .withLlm(properties.chatLlm())
            .withReference(toolishRag)
            .rendering("ragbot")                      // classpath:/prompts/ragbot.jinja
            .respondWithSystemPrompt(conversation, mapOf("properties" to properties))
        context.sendMessage(conversation.addMessage(assistantMessage))
    }
}
```

**Utility selection.** Among actions whose preconditions hold (input types, `trigger`, `spel:` `pre`
expressions), the planner picks the highest **net value = value - cost**. SpEL precondition:
`@Action(pre = ["spel:issueAssessment.urgency > 0.0"])`. Bindings are the camelCase class names.

## 3. @Cost: dynamic cost/value

Sources: `D/reference/annotations/page.adoc`, `D/reference/chatbots/page.adoc`

```kotlin
// (sketch)
@Cost(name = "clarifyCost")
fun clarifyCost(intent: CustomerIntent?, bb: Blackboard): Double =   // domain params MUST be nullable
    if (intent != null && intent.confidence < 0.6) 0.1 else 0.9      // return 0.0..1.0

@Action(canRerun = true, trigger = CustomerIntent::class, costMethod = "clarifyCost")
fun clarify(intent: CustomerIntent, conversation: Conversation, context: ActionContext) { /* ... */ }
```

Called at planning time, before the action runs. `valueMethod` works the same way. The chatbot page's
example returns 100/10 and omits `name`; the annotations page says the range is 0..1. Use 0..1 and always set `name`.

## 4. LLM calls and structured extraction (createObject)

Sources: `D/reference/types/page.adoc`, `D/reference/llms/page.adoc`, `D/reference/thinking/page.adoc`

All LLM calls go through `PromptRunner` (`context.ai().withLlm(...)` / `.withDefaultLlm()` /
`.withLlmByRole("best")`). Core methods: `createObject(prompt, Class)` (throws, which retries then replans),
`createObjectIfPossible` (returns null), `generateText`, `creating(Class).withExample(...).fromPrompt(...)`,
`rendering(template)`, `withReference`, `withToolObject`, `withGuardRails`, `thinking()`. Kotlin also has
the reified `createObject<T>(prompt)`. JSR-380 annotations on the target class are validated, with one
corrective retry, then `InvalidLlmReturnTypeException`.

```kotlin
// (sketch) P1.4 IntentExtractor: temperature 0, thinking left unset (see section 7)
data class CustomerIntent(
    val intent: IntentType,
    val items: List<RequestedItem>,
    val deliveryLocation: String?,     // Kotlin T? = required-but-nullable in the generated schema
    @field:DecimalMin("0.0") @field:DecimalMax("1.0") val selfRatedConfidence: Double,
)

fun extract(text: String, catalog: String, context: OperationContext): CustomerIntent =
    context.ai()
        .withLlm(LlmOptions.withLlmForRole("cheapest").withTemperature(0.0))   // withLlmForRole: (source)
        .createObject(
            "Extract the order from this customer message.\nCatalog:\n$catalog\nMessage:\n$text",
            CustomerIntent::class.java,
        )
```

Keep return types shallow for small local models (the docs say nesting depth is a proxy for the model
quality you need). Never let the LLM produce prices or totals: compute them in code from the DB.

## 5. RAG: ToolishRag + PropertyFilter (tenant scoping)

Source: `D/reference/rag/page.adoc` (more in `references/rag.md`)

`ToolishRag(name, description, searchOperations)` is an `LlmReference`. It exposes only the tools the
store supports (vectorSearch / textSearch / regexSearch / broadenChunk / zoomOut). Filters are invisible to the LLM.

```kotlin
// (sketch) per-request tenant scoping, after the doc's "Per-Request Scoping Pattern"
import com.embabel.agent.filter.PropertyFilter

@Action(canRerun = true, trigger = UserMessage::class)
fun answerProductQuestion(conversation: Conversation, business: BusinessContext, context: ActionContext) {
    val scoped = toolishRag.withMetadataFilter(PropertyFilter.eq("businessId", business.id))
    val reply = context.ai()
        .withLlmByRole("best")
        .withReference(scoped)
        .rendering("shop_assistant")
        .respondWithSystemPrompt(conversation, mapOf("business" to business))
    context.sendMessage(conversation.addMessage(reply))
}
```

- Filters work on **top-level** metadata keys only: write `businessId` into each chunk's metadata at ingestion.
- `PropertyFilter` lives in `com.embabel.agent.filter`. The old `com.embabel.agent.rag.filter.PropertyFilter`
  is a deprecated typealias *(source)*. Kotlin infix: `eq("a", x) and ne("status", "deleted")`, `!eq(...)`.
- Leave `threshold` to `SearchDefaults`. `topK` is the real limiter.
- **pgvector is a gap:** `embabel-rag-pgvector` is a separate, untagged repo built against embabel-agent
  0.4.0-SNAPSHOT. The documented alternative is `SpringVectorStoreVectorSearch(vectorStore)` over a Spring AI
  pgvector `VectorStore`, which translates metadata filters natively but exposes vector search only. See `references/rag.md`.

## 6. Guardrails

Source: `D/reference/guardrails/page.adoc` (more in `references/llm-calls.md`)

```kotlin
// (sketch) shapes follow the doc examples
class OffTopicGuardRail : UserInputGuardRail {
    override val name = "OffTopicGuardRail"
    override val description = "Blocks general-assistant requests"
    override fun validate(input: String, blackboard: Blackboard): ValidationResult =
        if (looksOffTopic(input))
            ValidationResult(false, listOf(ValidationError("off-topic", "Not about the shop", ValidationSeverity.CRITICAL)))
        else ValidationResult(true, emptyList())
}

class PriceClaimGuardRail : AssistantMessageGuardRail {
    override val name = "PriceClaimGuardRail"
    override val description = "Blocks prices/paid claims not backed by the DB"
    override fun validate(response: ThinkingResponse<*>, blackboard: Blackboard) = ValidationResult(true, emptyList())
    override fun validate(input: String, blackboard: Blackboard): ValidationResult = TODO("check against blackboard pricing")
}

context.ai().withLlmByRole("best").withGuardRails(OffTopicGuardRail(), PriceClaimGuardRail()) // per call
```

- `CRITICAL` on a **user-input** guardrail throws `GuardRailViolationException` before the LLM runs.
  Catch it in the action and reply politely, or the action fails. What `CRITICAL` does on an
  **assistant-message** guardrail is not documented, so do not rely on it to block. Post-check in code. See gaps.
- Global guardrails: `embabel.agent.guardrails.user-input` / `assistant-message` (comma-separated FQCNs),
  `fail-on-error`. These are **POJOs with no-arg constructors, not Spring beans**. Guardrails that need
  Spring beans should be `@Component`s passed per call through `withGuardRails`.
- Guardrails receive the `Blackboard`, so they can read business context and pricing results.

## 7. LLM roles, Ollama, thinking

Sources: `D/reference/configuration/page.adoc`, `D/reference/llms/page.adoc`, `D/reference/thinking/page.adoc`;
Ollama keys from `S/embabel-agent-autoconfigure/models/embabel-agent-ollama-autoconfigure/` *(source)*

```yaml
# (sketch) keys from docs + (source)
embabel:
  agent:
    platform:
      models:
        ollama:
          base-url: http://localhost:11434   # (source) required; falls back to spring.ai.ollama.base-url
      toolloop:                              # docs: recommended for small/local models
        max-iterations: 30
        empty-response:
          max-retries: 1
  models:
    default-llm: cheapest                    # may name a role
    default-embedding-model: embeddinggemma:latest
    roles:
      cheapest:
        ollama:                              # provider column: docker | lmstudio | ollama
          model: qwen3:8b
          temperature: 0.0
      best:
        ollama:
          model: qwen3:8b                    # choose from the Phase 1 eval
```

- *(source)* Ollama models register under the exact name `ollama list` shows (`qwen3:8b`, `gemma4:e4b`,
  `embeddinggemma:latest`). A model counts as an **embedding** model only if its name appears in the
  embedding config (`default-embedding-model` / `embedding-services`), so write the full tag.
- Flat alternative: `embabel.models.llms: {cheapest: ..., best: ...}`. The docs say this map "may not
  include the default LLM", so set `default-llm` to a role, as above.
- Code: `ai.withLlmByRole("best")`, `LlmOptions.withLlmForRole("best")` *(source)*, `@LlmCall(llm = "#best")`.
  An unresolvable role throws `NoSuitableModelException` at the point of use.
- **Thinking off (Ollama):** *(source)* with no `Thinking` set, Embabel sends `think=false`. That is the
  default, so leave it unset. `withoutThinking()` maps to `Thinking.NONE`, which for Ollama appears to
  *omit* `think` (model default: qwen3 thinks). Verify before using it. **Thinking on** for a retry:
  `.withThinking(Thinking.withTokenBudget(n))` gives `think=true`. The docs say Ollama thinking blocks are
  not extracted yet, so `ThinkingResponse.thinkingBlocks` is empty.

## 8. Cost tracking

Source: `D/reference/cost-tracking/page.adoc`

```kotlin
class OrganizationCostTracker : AgenticEventListener {
    private val costPerAgent = ConcurrentHashMap<String, DoubleAdder>()
    override fun onProcessEvent(event: AgentProcessEvent) {
        if (event is LlmInvocationEvent) {
            costPerAgent.computeIfAbsent(event.agentProcess.agent.name) { DoubleAdder() }
                .add(event.invocation.cost())
        }
    }
}
```

Events: `LlmInvocationEvent`, `EmbeddingInvocationEvent`. Fields: `invocation.usage`, `cost()`,
`costKnown`, `llmMetadata`, `agentProcess`, `iteration`, `interactionId`. Ollama services are
`PricingModel.ALL_YOU_CAN_EAT` *(source)*, so track **tokens and latency** locally. Cost is 0.
Registration: the docs say only "like any other Embabel event listener". `utilityFromPlatform` takes a
`listenerProvider` *(source)*. If you override it, also keep `OutputChannelHighlightingEventListener`. See gaps.
Budget-blocking pattern: a listener counts, and a `UserInputGuardRail` returns `CRITICAL` when over budget.

## 9. Testing

Source: `D/reference/testing/page.adoc` (more in `references/testing.md`)

```kotlin
// (sketch) after the doc's WriteAndReviewAgentTest
@Test
fun `extractor uses temperature 0 and includes catalog`() {
    val context = FakeOperationContext.create()
    context.expectResponse(CustomerIntent(IntentType.ORDER, listOf(), null, 0.9))
    extractor.extract("2 red dresses size M", catalogText, context)
    val call = context.llmInvocations.first()
    assertTrue(call.prompt.contains("red dresses"))
    assertEquals(0.0, call.interaction.llm.temperature!!, 0.001)
}
```

- `FakeOperationContext` (package `com.embabel.agent.test.unit`, in `embabel-agent-api`) is an
  `OperationContext`, **not** an `ActionContext` *(source)*. For actions that need `sendMessage`, put the
  logic in a method that takes `OperationContext`, or mock `ActionContext` with mockk.
- Integration: extend `EmbabelMockitoIntegrationTest` (`embabel-agent-test`) and use `whenCreateObject(contains(...), X::class.java)`,
  `whenGenerateText`, `verifyCreateObjectMatching`, `verifyNoMoreInteractions`. No real LLM calls.
- Action selection without Spring: `AgentMetadataReader().createAgentMetadata(instance)` +
  `IntegrationTestUtils.dummyAgentPlatform()` + `ProcessOptions.DEFAULT.withPlannerType(PlannerType.UTILITY)`.
- `embabel.agent.platform.test.mock-mode` (default `true`).

## 10. Audio transcription (embabel-agent-capabilities)

Source: `https://github.com/embabel/embabel-agent-capabilities/blob/main/README.md` (more in `references/capabilities-audio.md`)

The incubating library has a `Transcription` interface and `TranscriptionTools`, with Fornax4j
running `whisper-base.en` locally. **WAV input only** (so WhatsApp Ogg/Opus still needs ffmpeg). It needs
**Java 22+** and `--enable-native-access=ALL-UNNAMED`, it is not on Maven Central (`repo.embabel.com`),
version 0.3.1 builds against embabel-agent 1.5.4, and the README does not show the `Transcription`
method signature. PLAN.md's primary path (Ollama `/v1/audio/transcriptions` behind your own `Listener`)
does not involve Embabel at all. Treat capabilities as an optional fallback and verify it first.

## 11. Gaps / verify (summary; full list with sources in `references/gaps.md`)

1. Postgres conversation storage needs embabel-chat-store 0.7.0-SNAPSHOT (unreleased). 0.6.0 supports Neo4j, Memgraph and FalkorDB only, and both build against agent 1.5.3.
2. Chat store wants opaque UUIDv7 session IDs, but this repo uses `businessId:customerId`. Consider a mapping table.
3. `findSession` uses the process id. Session caching and eviction are yours to manage (in-memory process window: 1000).
4. pgvector RAG module is untagged and built against agent 0.4.0-SNAPSHOT. Prefer `SpringVectorStoreVectorSearch`, or verify.
5. No documented `CRITICAL` behaviour for `AssistantMessageGuardRail`.
6. `withoutThinking()` on Ollama may omit `think`. Ollama thinking blocks are not extracted.
7. Native structured output (JSON schema enforcement) is documented for OpenAI-compatible providers only, not Ollama.
8. Cost listener registration mechanism is not documented. Ollama cost is always 0.
9. `contextId` save-back semantics (when and what is persisted) are not specified.
10. Capabilities `Transcription` API signature and compatibility with 1.5.6 are not documented.
