# RAG details

Source: `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-docs/src/main/asciidoc/reference/rag/page.adoc`
plus `S/embabel-agent-rag/embabel-agent-rag-core/src/main/kotlin/com/embabel/agent/rag/tools/ToolishRag.kt` *(source)*

## Model

RAG is agentic and tool-based: the LLM decides when to search, rewrites queries, expands chunks and zooms out.
`ToolishRag` inspects which `SearchOperations` subinterfaces the store implements and exposes only those tools:

| Store implements | Tool exposed |
|---|---|
| `VectorSearch` | `vectorSearch(query, topK, [threshold])` |
| `TextSearch` | `textSearch(query, topK, [threshold])` (BM25, Lucene syntax) |
| `RegexSearchOperations` | `regexSearch(regex, topK)` |
| `ResultExpander` | `broadenChunk(chunkId, chunksToAdd)`, `zoomOut(id)` |

## ToolishRag constructor (v1.5.6, *source*)

```kotlin
data class ToolishRag @JvmOverloads constructor(
    override val name: String,
    override val description: String,
    private val searchOperations: SearchOperations,
    val goal: String = DEFAULT_GOAL,
    val formatter: RetrievableResultsFormatter = SimpleRetrievableResultsFormatter,
    val vectorSearchFor: List<Class<out Retrievable>> = listOf(Chunk::class.java),
    val textSearchFor: List<Class<out Retrievable>> = listOf(Chunk::class.java),
    val hints: List<PromptContributor> = listOf(),
    val listener: ResultsListener? = null,
    val metadataFilter: PropertyFilter? = null,
    val entityFilter: EntityFilter? = null,
    val maxZoomOutChars: Int = ...,
    val maxReadSectionChars: Int = ...,
    val childToolUsageNotes: String? = null,
    val searchDefaults: SearchDefaults = SearchDefaults.DEFAULT,
    val entitiesOnly: Boolean = false,
) : LlmReference, DelegatingTool, EagerSearch<ToolishRag>
```

Copy-style modifiers: `withMetadataFilter`, `withEntityFilter`, `withEntitiesOnly`, `withSearchDefaults`,
`withListener`, `withHint`, `withGoal`, `withFormatter`, `withSearchFor`, `withEagerSearchAbout(query, topK)` /
`withEagerSearchAbout(TextSimilaritySearchRequest)`.

- Lifecycle: safe to reuse, and cheap to create per call (create per call when you attach a per-request listener).
- Eager search preloads results as hints and still keeps the tools. It requires `VectorSearch`, otherwise it throws
  `UnsupportedOperationException` at configuration time. Filters apply to eager search too.
- Thresholds: let the LLM omit them. Set floors with
  `SearchDefaults(vectorSimilarityThreshold = 0.25, textSimilarityThreshold = 0.0)`. Full-text scores are now
  `score/(score+k)` in `[0,1)`. `RagRequest`'s default `similarityThreshold = 0.8` returns nothing on full-text paths.

## Filters

`com.embabel.agent.filter.PropertyFilter` (sealed): `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in`, `nin`, `contains`, `and`, `or`, `not`.
`com.embabel.agent.rag.filter.EntityFilter.hasAnyLabel(...)` extends it.

```kotlin
import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.filter.PropertyFilter.Companion.eq
import com.embabel.agent.filter.PropertyFilter.Companion.ne

val tenant = eq("businessId", businessId) and ne("status", "archived")
val scoped = toolishRag.withMetadataFilter(tenant)
// Kotlin `in` needs backticks: PropertyFilter.`in`("category", *ids.toTypedArray())
```

- `metadataFilter` applies to the `metadata` map of chunks (ingestion-time: owner, source, **businessId**).
  `entityFilter` applies to entity properties and labels.
- **Top-level keys only.** `"metadata.source"` or `"address.city"` will not match.
- Backend behaviour: Spring AI `VectorStore` translates metadata filters to `Filter.Expression` (native) and applies
  entity filters in memory. Lucene post-filters with an inflated topK. Neo4j/Drivine filters natively in Cypher.
  Custom stores can implement `FilteringVectorSearch` / `FilteringTextSearch` or fall back to `InMemoryPropertyFilter.filterResults(...)`.
- Per-request scoping is the documented multi-tenant pattern: one store, one `ToolishRag`, and `withMetadataFilter` per call.

## Stores relevant to this repo

1. **`SpringVectorStoreVectorSearch(vectorStore: VectorStore)`** (in `embabel-agent-rag-core` at 1.5.6, *source*).
   Implements `FilteringVectorSearch` and translates `PropertyFilter` to a Spring AI `Filter.Expression`, so a Spring AI
   pgvector `VectorStore` gets native `businessId` filtering. It only exposes vector search (no text, regex or expand tools).
   Ingestion into the Spring AI store (and putting `businessId` into document metadata) is then done with Spring AI
   APIs, which these docs do not cover. The Spring AI pgvector starter coordinates are not in the Embabel docs: verify.
2. **embabel-rag-pgvector** (`https://github.com/embabel/embabel-rag-pgvector`, README on main). `PgVectorStore`
   supports vector, full-text (tsvector), trigram fuzzy and hybrid (0.7 vec + 0.3 fts) search, auto-configures from a
   `DataSource`, infers the dimension from the `EmbeddingService`, and supports `policiesRag.withMetadataFilter(PropertyFilter.eq("tenantId", ...))`.
   **No tags. Its pom targets embabel-agent 0.4.0-SNAPSHOT**, and its README coordinates differ from its pom.
   Treat it as unverified with 1.5.6. Whether its filtering is native or in-memory is not stated.
3. **Lucene** (`embabel-agent-rag-lucene`): full-featured. In memory, or file-based via `.withIndexPath(...)`.
   Useful for tests and eval.

```kotlin
@Bean
fun luceneSearchOperations(modelProvider: ModelProvider, properties: RagbotProperties): LuceneSearchOperations {
    val embeddingService = modelProvider.getEmbeddingService(DefaultModelSelectionCriteria.INSTANCE)
    return LuceneSearchOperations
        .withName("docs")
        .withEmbeddingService(embeddingService)
        .withChunkerConfig(properties.chunkerConfig())
        .withIndexPath(Paths.get("./.lucene-index"))
        .buildAndLoadChunks()
}
```

## Ingestion

- `TikaHierarchicalContentReader` + `NeverRefreshExistingDocumentContentPolicy.INSTANCE.ingestUriIfNeeded(store, reader, uri)`.
- Chunker config: `maxChunkSize` (1500), `overlapSize` (200), `includeSectionTitleInChunk` (true).
- `AddTitlesChunkTransformer` is the recommended default `ChunkTransformer`.
- When a `@Configuration` injects `EmbeddingService` directly, add `@DependsOn` on the provider initializer bean
  (embedding beans are registered dynamically). For Ollama the initializer bean is `ollamaModelsInitializer` *(source)*.
  `ModelProvider` handles this internally.
- For a product catalog it is often better to put exact data (prices, stock) in tools backed by the DB (`@LlmTool`)
  and use RAG only for descriptive text and policies. Prices must never come from RAG text (PLAN non-goal).

## Tools (for DB-backed facts)

Source: `D/reference/tools/page.adoc`

```kotlin
class MathTools {
    @LlmTool(description = "add two numbers")
    fun add(a: Double, b: Double) = a + b
}
// attach: context.ai().withToolObject(MathTools())...
// inside a tool: AgentProcess.get()?.addObject(customer)  binds a result onto the blackboard
```

Unsupported parameter and return types: `Optional`, futures, reactive types, functional types.
