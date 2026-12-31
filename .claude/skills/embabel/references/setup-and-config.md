# Setup, coordinates and configuration keys (Embabel 1.5.6)

Doc root `D/` = `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-docs/src/main/asciidoc/`
Source root `S/` = `https://github.com/embabel/embabel-agent/blob/v1.5.6/`

## Maven coordinates and versions

Verified from `S/pom.xml`, `S/embabel-agent-dependencies/pom.xml`, `S/embabel-agent-starters/` and the
`embabel/embabel-build` v2.0.6 parent POM, unless noted otherwise.

| What | Coordinates | Notes |
|---|---|---|
| BOM | `com.embabel.agent:embabel-agent-dependencies:1.5.6` (import) | parent `embabel-agent-parent:1.5.6` uses `embabel-common` 2.0.7 |
| Base starter | `com.embabel.agent:embabel-agent-starter` | brings `embabel-agent-platform-autoconfigure` |
| Ollama | `com.embabel.agent:embabel-agent-starter-ollama` | brings `embabel-agent-ollama-autoconfigure` |
| Other starters at 1.5.6 | `-starter-platform`, `-starter-webmvc`, `-starter-shell`, `-starter-jdbc`, `-starter-observability`, `-starter-onnx`, `-starter-dockermodels`, `-starter-lmstudio`, `-starter-byok`, ... | under `S/embabel-agent-starters/` |
| RAG core (ToolishRag, SpringVectorStoreVectorSearch) | `com.embabel.agent:embabel-agent-rag-core` | also `-rag-lucene`, `-rag-tika`, `-rag-pipeline` (`D/reference/rag/page.adoc`) |
| Test (integration) | `com.embabel.agent:embabel-agent-test` | `EmbabelMockitoIntegrationTest`; `-test-common` is also in the BOM |
| Fakes (unit) | in `embabel-agent-api` | `com.embabel.agent.test.unit.FakeOperationContext` / `FakePromptRunner` *(source)* |
| Agent-process persistence | `com.embabel.agent:embabel-agent-starter-jdbc` | `D/reference/persistence/page.adoc` (this is process snapshots, not chat history) |
| Netty HTTP client | `com.embabel.agent:embabel-agent-netty-client-autoconfigure` | optional (`D/reference/configuration/page.adoc`) |
| Chat store | `com.embabel.agent:embabel-agent-starter-chat-store` | **separate repo**. README (main) shows `0.7.0-SNAPSHOT`; latest tag `v0.6.0`; both build against embabel-agent **1.5.3**. The chatbots doc instead names `com.embabel.agent:embabel-chat-store` with no version. |
| pgvector RAG | README: `com.embabel.agent:embabel-agent-rag-pgvector:${embabel.version}`; its pom: `com.embabel.rag:embabel-rag-pgvector:0.1.0-SNAPSHOT` | **separate, untagged repo**, built against embabel-agent `0.4.0-SNAPSHOT`. Not in the 1.5.6 BOM. |
| Capabilities | `com.embabel.agent:embabel-agent-starter-capabilities:0.3.1` | from `repo.embabel.com/artifactory/libs-release`; built against embabel-agent 1.5.4; Java 22+ |

Toolchain from `embabel-build` v2.0.6 (the parent of 1.5.6): **Java 21, Kotlin 2.2.21, Spring Boot 4.1.0**.
Spring AI is 2.x (per a comment in the Ollama autoconfigure tests; exact version not checked). The
kotlin-agent-template README still says "Spring Boot 3.5.9 and Embabel 0.3.1", which is stale. Align the
template with the 1.5.6 BOM.

Application class: a plain `@SpringBootApplication` + `runApplication<...>(*args)` (`D/reference/configuration/page.adoc`).

## Models and roles (`ConfigurableModelProviderProperties`)

Source: `D/reference/configuration/page.adoc`, `D/reference/llms/page.adoc`

| Key | Default | Meaning |
|---|---|---|
| `embabel.models.default-llm` | `gpt-5.6-luna` | LLM name **or a role** (resolved per call). Always override. |
| `embabel.models.default-embedding-model` | null | Embedding model name or role |
| `embabel.models.llms.<role>` | `{}` | Flat role to model. "May not include the default LLM." Unregistered names are fatal at startup. |
| `embabel.models.embedding-services.<role>` | `{}` | Role to embedding service |
| `embabel.models.roles.<role>.<provider>.model` / `.temperature` / `.reasoning-effort` | | Per-provider role mapping. Provider column `ollama` is tolerated at startup when the model is not pulled yet. |
| `embabel.models.embedding-roles.<role>.<provider>` | | Embedding counterpart |
| `embabel.agent.platform.models.local-discovery.enabled` / `refresh-interval` (10s) / `miss-refresh-interval` (1s) | `true` | Re-ask local runners (Ollama) for models pulled after startup |

Resolution rules: an explicit caller setting wins over the role (`withLlmByRole("cheapest").withTemperature(0.9)` keeps 0.9).
An unsatisfiable role throws `NoSuitableModelException` at the point of use, and there is no silent fallback.

`LlmOptions` (in `embabel-agent-common/embabel-agent-ai` at 1.5.6 *(source)*): `withModel`, `withLlmForRole`,
`withDefaultLlm`, `withAutoLlm`, `withFirstAvailableLlmOf`, and the instance methods `withTemperature`, `withTopP`,
`withTopK`, `withMaxTokens`, `withThinking`, `withoutThinking`, `withTimeout`, `withReasoningEffort`. The types
doc lists a `withRole(String)`, but no such method exists in the 1.5.6 source. Use `withLlmForRole`. `LlmOptions`
is deserializable, so it can be a typed property in `application.yml`.

## Ollama *(source: `S/embabel-agent-autoconfigure/models/embabel-agent-ollama-autoconfigure/`)*

The docs have no Ollama config section. From `OllamaModelsConfig.kt` and `OllamaNodeProperties.kt`:

| Key | Notes |
|---|---|
| `embabel.agent.platform.models.ollama.base-url` | Falls back to `spring.ai.ollama.base-url`. If both are empty and no nodes are set, the log says "No Ollama configuration found" and no models are registered. |
| `embabel.agent.platform.models.ollama.nodes[i].name` / `.base-url` | Multi-node; models register as `<node>-<model>` |

- Discovery calls `GET {base-url}/api/tags` at startup (2 s timeout), and later for late-arriving models.
- The LLM service name is the raw Ollama name (`qwen3:8b`). The bean name is `ollamaModel-qwen3-8b`.
- A model is registered as an **embedding** service only if its name is in the configured embedding names
  (`allWellKnownEmbeddingServiceNames()`). Otherwise it is registered as an LLM.
- Provider constant: `OllamaModels.PROVIDER = "Ollama"`. Pricing is `ALL_YOU_CAN_EAT`. `thinkingSupported = true`.
- Options sent: temperature, topP, topK, presence/frequency penalty, `numPredict` (= maxTokens), `think`.
- `think` mapping (`OllamaOptionsConverter`, with tests in `OllamaOptionsConverterTest.kt`):
  `thinking == null` gives `think=false` (tested). `Thinking.withExtraction()` (no budget) omits `think` (tested).
  A token budget gives `think=true`. `Thinking.NONE` (from `withoutThinking()`) has no budget and so, by reading
  the code, is **omitted** (not tested).
- Env var for Embabel's own Ollama ITs: `OLLAMA_BASE_URL` (`D/reference/testing/page.adoc`).

Example for this repo (*sketch*):

```yaml
embabel:
  agent:
    platform:
      models:
        ollama:
          base-url: ${OLLAMA_BASE_URL:http://localhost:11434}
  models:
    default-llm: cheapest
    default-embedding-model: embeddinggemma:latest
    roles:
      cheapest:
        ollama:
          model: qwen3:8b
          temperature: 0.0
      best:
        ollama:
          model: qwen3:8b
```

## Tool loop (small/local models)

Source: `D/reference/configuration/page.adoc`, `D/reference/llms/page.adoc` ("Tuning for Smaller and Local Models")

| Key | Default | Notes |
|---|---|---|
| `embabel.agent.platform.toolloop.max-iterations` | 20 | Per call: `PromptRunner.withMaxToolIterations`. Over the cap throws `MaxIterationsExceededException`. |
| `embabel.agent.platform.toolloop.empty-response.max-retries` | 0 | Set to 1 for qwen-class models (nudges a silent model once) |
| `embabel.agent.platform.toolloop.empty-response.nudge-message` | built-in | |
| `embabel.agent.platform.toolloop.tool-not-found.max-retries` | | "did you mean X?" auto-correction |
| `embabel.agent.platform.toolloop.type` | `default` | `parallel` is experimental |

## LLM operations / data binding

| Key | Default |
|---|---|
| `embabel.agent.platform.llm-operations.prompts.generate-examples-by-default` | `true` |
| `embabel.agent.platform.llm-operations.prompts.default-timeout` | `60s` |
| `embabel.agent.platform.llm-operations.data-binding.max-attempts` | `10` |
| `embabel.agent.platform.llm-operations.data-binding.fixed-backoff-millis` | `30` |
| `embabel.agent.platform.http-client.connect-timeout` / `read-timeout` | `25s` / `5m` (needs the netty module) |

## Templates (Jinja)

| Key | Default |
|---|---|
| `embabel.agent.platform.template.prefix` | `classpath:/prompts/` |
| `embabel.agent.platform.template.suffix` | `.jinja` |
| `embabel.agent.platform.template.fail-on-unknown-tokens` | `false` |
| `embabel.agent.platform.template.nested-interpretation-enabled` | `false`. **Never enable it with customer text** (template injection). |

## Guardrails (global)

Source: `D/reference/guardrails/page.adoc`

```properties
embabel.agent.guardrails.user-input=com.example.ProfanityFilter,com.example.LengthValidator
embabel.agent.guardrails.assistant-message=com.example.OutputValidator
embabel.agent.guardrails.fail-on-error=false   # true in prod: startup fails on a bad class
```

## Platform, planner, process repository

| Key | Default |
|---|---|
| `embabel.agent.platform.scanning.annotation` | `true` |
| `embabel.agent.platform.process-repository.window-size` | `1000` (in-memory processes, oldest evicted; this affects long-lived chat processes) |
| `embabel.agent.platform.test.mock-mode` | `true` |
| `embabel.agent.platform.rest.process-status-enabled` / `process-kill-enabled` / `process-events-enabled` | `true`. Consider disabling the built-in REST endpoints in prod. |
| `embabel.agent.logging.personality` | none |

## Agent-process persistence (not conversation storage)

Source: `D/reference/persistence/page.adoc`. Checkpoints `WAITING`/finished processes for HITL restore.

```properties
embabel.agent.platform.persistence.provider=jdbc
embabel.agent.platform.persistence.enabled=true
embabel.agent.platform.persistence.checkpoint-policy=LIFECYCLE   # or WAITING
```

You must apply the `agent_process_snapshots` DDL yourself (Postgres `bytea`). Only `InMemoryBlackboard` is
supported, with one pending awaitable per process. Whether a chat process that pauses on its next `UserMessage`
counts as `WAITING` is not documented (see gaps).

## Chat store (embabel-chat-store, README on main)

```yaml
database:
  datasources:
    neo:                       # the key name the README uses, even for Postgres
      type: POSTGRES           # NEO4J | FALKORDB | MEMGRAPH | ORACLE | POSTGRES (Postgres: 0.7.0-SNAPSHOT only)
      host: localhost
      port: 5432
      database-name: app
      user-name: app
      password: secret
embabel:
  chat:
    store:
      enabled: true
      title-after-message-count: 1
      delete-asset-content: true
      vector-index:
        enabled: true          # set false if pgvector is not installed, or startup fails
        similarity-function: cosine
```

Postgres also needs `org.postgresql:postgresql` on the classpath and a `ChatSessionRepository` bean (see
`chatbots-and-chat-store.md`). This is a Drivine datasource, separate from `spring.datasource`.

## pgvector RAG (embabel-rag-pgvector README; unverified against 1.5.6)

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/embabel_rag
embabel.rag.pgvector:
  name: my-rag-store
  # content-element-table: content_elements, schema-name: public, embedding-dimension: 1536 (inferred),
  # vector-weight: 0.7, fts-weight: 0.3, fuzzy-threshold: 0.2
```
