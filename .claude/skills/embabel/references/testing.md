# Testing Embabel code

Source: `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-docs/src/main/asciidoc/reference/testing/page.adoc`,
`https://github.com/embabel/kotlin-agent-template/blob/main/README.md`, and the fakes *(source)*:
`S/embabel-agent-api/src/main/kotlin/com/embabel/agent/test/unit/FakeOperationContext.kt` and `FakePromptRunner.kt`

## Unit tests: FakeOperationContext + FakePromptRunner

```kotlin
internal class WriteAndReviewAgentTest {
    @Test
    fun testCraftStory() {
        val agent = WriteAndReviewAgent(200, 400)
        val context = FakeOperationContext.create()
        val promptRunner = context.promptRunner() as FakePromptRunner
        context.expectResponse(Story("One upon a time Sir Galahad . . "))

        agent.craftStory(UserInput("Tell me a story about a brave knight", Instant.now()), context)

        Assertions.assertTrue(promptRunner.llmInvocations.first().prompt.contains("knight"))
        val actual = promptRunner.llmInvocations.first().interaction.llm.temperature
        Assertions.assertEquals(0.9, actual, 0.01)
    }
}
```

- `context.expectResponse(x)` queues responses in order, one per LLM call. `context.llmInvocations` gives the recorded calls.
- Per invocation: `.prompt`, `.messages`, `.interaction.llm` (an `LlmOptions`: `temperature`, `thinking`, ...),
  `.interaction.tools` (from `withToolObject`/`withTool`), `.interaction.toolGroups`.
- The template README variant: `context.llmInvocations.first().messages.first().content`.
- *(source)* `FakeOperationContext` implements `OperationContext` (and `Blackboard` via the dummy process). It is **not**
  an `ActionContext`, so it has no `sendMessage`. Options for chat actions:
  1. Keep LLM logic in functions taking `OperationContext` (testable with fakes), and keep the `@Action` method thin.
  2. Mock `ActionContext` with mockk (the docs name mockk as the Kotlin choice) and verify `sendMessage`.
- *(source)* `FakePromptRunner` supports `createObject`, `createObjectIfPossible`, `creating(...)`, `rendering(...)`
  (through a delegate), `evaluateCondition` (always true), `withGuardRails`, `withLlm`, and tool attachment.
  Streaming and the `*WithThinking` delegate methods are `TODO("Not yet implemented")`, so `thinking()` paths cannot be
  unit-tested with the fake. `supportsThinking()` returns false.
- Blackboard-dependent code: `FakeOperationContext` delegates `Blackboard` to its dummy agent process, so you can add
  objects before calling the code under test (*source*; the docs do not show it).
- Decision services: `FakeOperationContext.withDecisionServices(registry)`.

## Integration tests: EmbabelMockitoIntegrationTest (`embabel-agent-test`)

Runs Spring Boot with a real `AgentPlatform` that has loaded your agents, and a mocked LLM layer.

```kotlin
class StoryWriterIntegrationTest : EmbabelMockitoIntegrationTest() {
    @Test
    fun `should execute complete workflow`() {
        whenCreateObject(contains("Craft a short story"), Story::class.java).thenReturn(story)
        whenGenerateText(contains("You will be given a short story to review")).thenReturn(reviewedStory.review)

        val result = AgentInvocation.create(agentPlatform, ReviewedStory::class.java).invoke(input)

        verifyCreateObjectMatching({ prompt -> prompt.contains("Craft a short story") }, Story::class.java) { llm ->
            llm.llm.temperature == 0.9 && llm.toolGroups.isEmpty()
        }
        verifyGenerateTextMatching { prompt -> prompt.contains("You will be given a short story to review") }
        verifyNoMoreInteractions()
    }
}
```

- Provides `agentPlatform` and `llmOperations`. Call `supportsStreaming(true)` for streaming.
- `AgentInvocation` targets goal-based `@Agent`s. For the chatbot, create a session from the `Chatbot` bean with an
  in-memory `OutputChannel` that collects `MessageOutputChannelEvent`s, then `onUserMessage(...)` and assert. This is
  composed from documented pieces. The docs have no chatbot integration-test example.
- How `respondWithSystemPrompt`/`respond` calls are stubbed in `EmbabelMockitoIntegrationTest` (`whenGenerateText`?) is
  **not documented**. Check the class source (`S/embabel-agent-test-support/embabel-agent-test/src/main/java/com/embabel/agent/test/integration/EmbabelMockitoIntegrationTest.java`).
- Testcontainers is the recommended way to test with real databases (Postgres/pgvector, chat store).

## Action-selection tests without Spring (useful for P3.8)

```java
var reader = new AgentMetadataReader();
var agent = reader.createAgentMetadata(instance);
var ap = IntegrationTestUtils.dummyAgentPlatform();
var agentProcess = ap.createAgentProcess(
        agent,
        ProcessOptions.DEFAULT.withPlannerType(PlannerType.UTILITY),
        Map.of("input", new JavaRetryTestInput("test")));      // keys match parameter names
agentProcess.run().resultOfType(JavaRetryTestOutput.class);
```

(Java in the docs. The Kotlin translation is mechanical: `mapOf("input" to ...)`, `resultOfType(X::class.java)`.)
The example uses an `@Agent`. Whether `createAgentMetadata` accepts an `@EmbabelComponent` is not stated.
`UtilityInvocation.on(platform).createPlatformAgent()` is what the chatbot uses *(source)*.

## Live-LLM tests

- Name them `*IT` and run them in a separate Maven profile (the Embabel repo uses `-Pintegration-tests`; `*IT` is
  excluded from plain `mvn test`).
- Skip them when the provider is unavailable (Embabel's own ITs use `OLLAMA_BASE_URL`).
- Embabel's `thinking` test profile sets `logging.level.com.embabel.common.core.thinking=DEBUG`.

## Test-related config

- `embabel.agent.platform.test.mock-mode` (default `true`).
- `embabel.agent.platform.persistence.enabled=false` disables snapshot persistence in tests.
