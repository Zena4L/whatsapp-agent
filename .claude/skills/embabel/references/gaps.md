# Gaps, conflicts and things to verify (Embabel 1.5.6)

Each item names where it came from. "Docs" means the v1.5.6 asciidoc pages. "Source" means the v1.5.6 code,
read through `gh api`. Resolve an item by reading the cited code or by a small spike, then update this file.

## Conversation persistence

1. **Postgres chat storage is unreleased.** The embabel-chat-store README on main (0.7.0-SNAPSHOT) adds Postgres
   (and Oracle). The latest tag, v0.6.0, documents only Neo4j, Memgraph and FalkorDB. Both build against
   embabel-agent 1.5.3, not 1.5.6. Options: (a) depend on the snapshot and verify against 1.5.6; (b) run a graph DB
   for chat history; (c) write a custom JDBC `ConversationFactory` (the interface is small, see `chatbots-and-chat-store.md`).
2. **Session-ID conflict.** The chat store says session IDs are opaque UUIDv7 and that meaningful or prefixed IDs break
   `SessionOrder.CREATED`. PLAN P3.1 uses `conversationId = businessId:customerId`. Consider a
   `(businessId, customerId) -> UUIDv7` mapping table and pass the UUID as `conversationId`.
3. **Artifact name conflict.** The chatbots doc says `com.embabel.agent:embabel-chat-store` (no version). The chat-store
   README says `com.embabel.agent:embabel-agent-starter-chat-store`. Use the starter for auto-configuration.
4. **Method name conflict.** The chat-store README uses `conversationFactoryProvider.get(STORED)`. At agent 1.5.6 the
   interface method is `getFactory(...)` *(source)*.
5. **Resolved for this repo (2026-12-31):** we don't use `AgentProcessChatbot`/`findSession`. `AgentRunner` creates one
   process per message with `AgentPlatform.createAgentProcess(UtilityInvocation.on(platform).createPlatformAgent(), ...)`,
   binds the conversation under `"conversation"` (as the chatbot does), adds a `Turn`, then the trigger object.
   Original note: **`findSession` is keyed by agent-process id** *(source)*, not by the conversationId you pass. The session registry,
   reuse versus re-create per message, and eviction (`process-repository.window-size` = 1000) are your design. Not documented.
6. **Avoided (2026-12-31):** no `contextId` is passed; business context is loaded per message. Original note:
   **`contextId` semantics are vague.** The docs say blackboard changes "can be persisted back to the context". They do
   not say when, what, or which backing store. With `contextId = businessId`, objects added during one customer's
   session could reach other customers' sessions. Verify in `AgentPlatform` context storage before adding anything
   customer-specific, or load business context explicitly instead.
7. **Agent-process persistence vs chat.** `embabel-agent-starter-jdbc` snapshots `WAITING`/finished processes. Whether a
   chat process waiting for its next `UserMessage` counts as `WAITING` (and so survives restarts) is not documented.
8. **Default chat-store embedding.** When an `Ai` bean exists, the chat store auto-wires a `MessageEmbedder` that embeds
   every persisted message with the default embedding model (`embeddinggemma`). It also declares a vector index sized
   to that model. This adds load. Override `MessageEmbedder`, or set `vector-index.enabled: false`, if unwanted.

## RAG / pgvector

9. **embabel-rag-pgvector is not aligned with 1.5.6.** It has no tags, its pom targets embabel-agent `0.4.0-SNAPSHOT`,
   its README coordinates (`com.embabel.agent:embabel-agent-rag-pgvector`) differ from its pom
   (`com.embabel.rag:embabel-rag-pgvector:0.1.0-SNAPSHOT`), and it is not in the 1.5.6 BOM. It does not say whether
   `withMetadataFilter` is applied natively in SQL or in memory.
10. **Spring AI pgvector path.** `SpringVectorStoreVectorSearch` is in rag-core 1.5.6 and translates filters natively
    *(source)*. Spring AI starter coordinates, ingestion, and putting `businessId` into document metadata come from
    Spring AI docs, not Embabel docs. It exposes vector search only.
11. Filters support top-level keys only (docs).

## LLMs / Ollama

12. **No Ollama section in the configuration docs.** The keys (`embabel.agent.platform.models.ollama.base-url`, `nodes[]`)
    and naming behaviour were read from `OllamaModelsConfig.kt` / `OllamaNodeProperties.kt` *(source)*. A class comment
    says models load only "if the 'ollama' profile is set", but the code checks only base-url and nodes. Verify at startup
    (look for "Using default Ollama instance at" and "Discovered N Ollama models" in the logs).
13. **Embedding classification.** An Ollama model is registered as an embedding service only if its exact name (for
    example `embeddinggemma:latest`) is in the configured embedding names *(source)*. With a wrong tag it is registered as
    an LLM and embedding lookups fail.
14. **`embabel.models.llms` "may not include the default LLM"** (docs). Setting `default-llm` to a role avoids the
    question. Whether two roles may map to the same model is not stated.
15. **Provider column casing.** The docs use `ollama` as the `roles.<role>.<provider>` key, while `OllamaModels.PROVIDER = "Ollama"`.
    The docs example is presumably case-insensitive. Verify that the role resolves.
16. **Thinking control on Ollama.** *(source)* No `Thinking` sends `think=false` (tested in `OllamaOptionsConverterTest`).
    `withoutThinking()` gives `Thinking.NONE`, which by code reading omits `think`, so qwen3 may think. This is untested
    upstream. Verify with request logging. The docs say Ollama thinking blocks are not extracted.
17. **Native structured output** (provider-enforced JSON schema) is documented for OpenAI-compatible providers. It is
    unknown for Ollama via `OllamaChatModel`. Expect prompt-based schema plus binding plus retry.
18. `LlmOptions.withRole(String)` is listed in the types doc but does not exist at 1.5.6. Use `LlmOptions.withLlmForRole(role)`
    *(source)* or `ai.withLlmByRole(role)` (docs).
19. Audio input to a chat model through `PromptRunner` (for `gemma4:e4b` listening) is not documented. Only images
    (`AgentImage`) and documents (`AgentDocument`) are.

## Actions / planning

- **Verified (2026-12-31, AbstractAgentProcess/UtilityPlanner source + tests):** `trigger = X::class` means "X is the
  blackboard's last entry". A Unit-returning action adds nothing, so make chat actions return an object nobody is
  triggered by (we return `TurnHandled`); the utility planner then finds 0 available actions and the process stops.
  `@Cost` methods with nullable blackboard params work; the planner logs `N/M known actions available` with net values.

20. **@Cost range conflict.** The annotations doc says `@Cost` returns 0.0..1.0 and shows `@Cost(name = ...)`. The chatbots
    doc example returns 100/10 and omits `name` (linking by method name). Use 0..1 and set `name`.
21. Whether `AgentMetadataReader.createAgentMetadata` works on an `@EmbabelComponent` (for action-selection tests) is not
    stated. The chatbot uses `UtilityInvocation.on(platform).createPlatformAgent()` *(source)*.

## Guardrails

22. **`AssistantMessageGuardRail` + `CRITICAL`.** The docs say only that `CRITICAL` throws for *user input* guardrails.
    Assistant-message behaviour is unspecified, so do not rely on it to block a reply. Add an explicit code check before `sendMessage`.
23. Multi-turn user guardrails receive all user messages combined. Off-topic detection on the full history may
    misfire. Override `validate(userMessages, bb)` to look at the latest message.

## Cost tracking

24. **Listener registration** is described only as "like any other Embabel event listener". Verified: `utilityFromPlatform`'s
    `listenerProvider` and `ProcessOptions.listeners` *(source)*. Whether `AgenticEventListener` Spring beans are
    auto-registered is not verified. Ollama is `ALL_YOU_CAN_EAT`, so cost is 0. Whether `costKnown` is true for it is not stated.

## Testing

25. `FakeOperationContext` is not an `ActionContext` (no `sendMessage`) *(source)*. `FakePromptRunner` thinking and
    streaming methods are `TODO`.
26. Stubbing `respondWithSystemPrompt` / `respond` in `EmbabelMockitoIntegrationTest` is not documented, and there is no
    chatbot integration-test example.

## Capabilities (audio)

27. The `Transcription` method signature is not in the README. It is incubating, needs Java 22+ (Embabel 1.5.6 uses Java 21),
    is built against embabel-agent 1.5.4, is published only on repo.embabel.com, takes WAV only, and its example model is
    English-only (`whisper-base.en`).

## Version metadata

28. The kotlin-agent-template README says Spring Boot 3.5.9 / Embabel 0.3.1. The 1.5.6 parent (`embabel-build` 2.0.6)
    uses Java 21, Kotlin 2.2.21, Spring Boot 4.1.0. Generate from the template, then align to the 1.5.6 BOM and check the
    Spring Boot major version.

## Doc pages not read for this skill (read them if a task needs them)

`reference/agent-process` (Budget, EarlyTerminationPolicy), `reference/states` (@State), `reference/templates`,
`reference/streaming`, `reference/agent-platform`, `reference/troubleshooting`, `getting-started/*` other than quickstart
(environment setup and provider dependencies). All are under
`https://github.com/embabel/embabel-agent/tree/v1.5.6/embabel-agent-docs/src/main/asciidoc/`.
