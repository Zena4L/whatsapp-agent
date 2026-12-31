# Chatbots, sessions and conversation persistence

Sources:
- `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-docs/src/main/asciidoc/reference/chatbots/page.adoc`
- `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-api/src/main/kotlin/com/embabel/chat/agent/AgentProcessChatbot.kt` *(source)*
- `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-api/src/main/kotlin/com/embabel/chat/Chatbot.kt` *(source)*
- `https://github.com/embabel/embabel-agent/blob/v1.5.6/embabel-agent-api/src/main/kotlin/com/embabel/chat/ConversationFactory.kt` *(source)*
- `https://github.com/embabel/embabel-chat-store/blob/main/README.md` (0.7.0-SNAPSHOT)

## What happens on `createSession` and `onUserMessage` *(source, AgentProcessChatbot.kt at v1.5.6)*

`createSession(user, outputChannel, contextId, conversationId, budget)`:
1. If `conversationId != null`, calls `conversationFactory.load(conversationId)`.
2. Creates a new `AgentProcess` from `agentSource.resolveAgent(user)`. For `utilityFromPlatform` that is
   `UtilityInvocation.on(agentPlatform).createPlatformAgent()`. `ProcessOptions` gets
   `contextId`, `outputChannel`, listeners, `Identities(forUser = user)`, verbosity, `PlannerType.UTILITY`, and `budget ?: Budget()`.
3. If a conversation was loaded, binds it under the blackboard key `"conversation"`. Otherwise the session
   creates `conversationFactory.create(conversationId ?: agentProcess.id)` and binds it.
4. Calls `agentProcess.run()` once (normally does nothing until a message arrives).

`onUserMessage(msg)`: `conversation.addMessage(msg)`, `agentProcess.addObject(msg)`, `agentProcess.run()`.
This is **synchronous**. `onTrigger(ChatTrigger)` does the same for non-message events (the message is not added to the conversation).

`findSession(conversationId)` calls `agentPlatform.getAgentProcess(conversationId)`, which is a **process-id**
lookup. With a caller-supplied conversationId the process id is still a generated name, so `findSession("biz:cust")`
returns null. Options:
- keep `Map<conversationKey, ChatSession>` (or the process id) in your own session registry, with an eviction
  policy. In-memory processes are evicted after `process-repository.window-size` (1000).
- or call `createSession` again per inbound message with the same `conversationId`. History is reloaded from the
  store, but anything else on the old blackboard is lost unless it came from `contextId`.

The constructor, for full control (*source*):

```kotlin
AgentProcessChatbot(
    agentPlatform: AgentPlatform,
    agentSource: AgentSource,                        // fun interface: (User?) -> Agent
    conversationFactory: ConversationFactory = InMemoryConversationFactory(),
    listenerProvider: ListenerProvider = ListenerProvider { _, _ -> emptyList() },
    plannerType: PlannerType = PlannerType.GOAP,
    verbosity: Verbosity = Verbosity(),
)

AgentProcessChatbot.utilityFromPlatform(
    agentPlatform,
    conversationFactory = InMemoryConversationFactory(),
    verbosity = Verbosity(),                          // Verbosity().showPrompts() for debugging
    listenerProvider = ListenerProvider { _, outputChannel ->
        listOf(OutputChannelHighlightingEventListener(outputChannel))
    },
)
```

## Message triggering (doc)

1. The chatbot adds the `UserMessage` to the `Conversation` and to the blackboard.
2. The planner evaluates all actions whose trigger conditions hold.
3. Utility picks the highest value (lowest cost).
4. The action receives `Conversation` (with the new message) by injection.

Pattern for this repo (*sketch*, design suggestion): a cheap `extractIntent` action triggered by `UserMessage`
returns a `CustomerIntent`. Then `proposeOrder` / `clarify` / `answerProductQuestion`, triggered by
`CustomerIntent` with `@Cost` methods, compete on net value. Every chat action needs `canRerun = true`.

## Replies: OutputChannel *(source: `S/embabel-agent-api/src/main/kotlin/com/embabel/agent/api/channel/OutputChannel.kt`)*

```kotlin
interface OutputChannel { fun send(event: OutputChannelEvent) }
// events: MessageOutputChannelEvent(processId, message: Message), ContentOutputChannelEvent,
// LoggingOutputChannelEvent(processId, message, level, throwable), ProgressOutputChannelEvent(processId, message)
```

`ActionContext.sendMessage(message)` sends a `MessageOutputChannelEvent`. `sendAndSave(message)` sends it and
adds it to the single `Conversation` on the blackboard. `updateProgress(text)` sends a `ProgressOutputChannelEvent`
(a candidate for the WhatsApp typing indicator). A WhatsApp `OutputChannel` (P3.2) should handle
`MessageOutputChannelEvent` (map `AssistantMessage` to a text or interactive message) and ignore or log the others.
Channels compose with `+` (`MulticastOutputChannel`).

`User`: `com.embabel.agent.api.identity.User` (`id`, `displayName`, `username`, `email?`), with the built-in
`SimpleUser(id, displayName, username, email)` *(source)*. The chat store has `SimpleStoredUser` and `StoredUser`.

## Messages, assets, templates (doc)

- `UserMessage(content, assets = ...)`, `AssistantMessage(content, assets = ...)`, `SystemMessage`.
- `Conversation`: `messages`, `assetTracker`, `assets`, `addMessage(m): Message`, `lastMessageIfBeFromUser()`.
  `conversation.mostRecent(5).references()` exposes assets to the LLM as tools.
- Durable assets: `assetTracker.addDurablyReturnedAssets(tool, FileSystemAssetStore(path))`. Only `DurableAsset`
  is persisted by the chat store (bytes live in the `AssetStore`, not the DB). This is relevant for storing voice-note audio.
- Prompt templates: `.rendering("name")` loads `prompts/name.jinja`. `{% include %}` works for shared guardrail/persona
  elements. Resilient reply:

```kotlin
val assistantMessage = context.ai()
    .rendering("ragbot")
    .respond(conversation, model) { error ->
        logger.error("Failed to generate response", error)
        AssistantMessage("Sorry, something went wrong. Please try again.")
    }
```

- Goals are optional for chatbots. Add one only for terminating, wizard-style flows. `@State` classes can model
  conversation state (see `D/reference/states/page.adoc`, which this skill has not read).

## Conversation storage

`ConversationStoreType.IN_MEMORY` | `STORED`. `ConversationFactory` (*source*):

```kotlin
interface ConversationFactory {
    val storeType: ConversationStoreType
    fun create(id: String): Conversation
    fun load(id: String): Conversation? = null
    fun createForParticipants(id: String, user: User, agent: User? = null, title: String? = null): Conversation = create(id)
}
interface ConversationFactoryProvider {
    fun getFactory(type: ConversationStoreType): ConversationFactory
    fun getFactoryOrNull(type: ConversationStoreType): ConversationFactory?
    fun availableTypes(): Set<ConversationStoreType>
}
```

The chat-store README writes `conversationFactoryProvider.get(ConversationStoreType.STORED)`. At agent 1.5.6 the
method is `getFactory` (or Kotlin `get` may come from elsewhere: verify). `InMemoryConversationFactory` can
publish `MessageEvent(ADDED)` if given an `ApplicationEventPublisher`.

A custom JDBC `ConversationFactory` over your own Flyway tables is a legitimate fallback if the chat store does not
fit. It is not documented; implement `create`/`load` and a `Conversation`.

## embabel-chat-store (README on main, 0.7.0-SNAPSHOT)

- Databases: Neo4j, FalkorDB, Memgraph, Oracle 23ai+, **Postgres 14+ (new; vector index via pgvector HNSW)**.
  The v0.6.0 README mentions only Neo4j, Memgraph and FalkorDB.
- Starter `com.embabel.agent:embabel-agent-starter-chat-store`. Postgres also needs `org.postgresql:postgresql`.
- Required bean:

```kotlin
@Bean
fun chatSessionRepository(
    factory: GraphObjectManagerFactory,
    persistenceManager: PersistenceManager,
    eventPublisher: ApplicationEventPublisher,
): ChatSessionRepository =
    ChatSessionRepositoryImpl(factory.stateless(), persistenceManager, eventPublisher)
```

- Auto-configured beans: `storedConversationFactory`, `inMemoryConversationFactory`, `conversationFactoryProvider`,
  `titleGenerator` and `messageEmbedder` (when an `Ai` bean exists; **every message gets embedded** with the default
  embedding model. Override `MessageEmbedder` to skip), `chatStoreVectorIndexSchema`, `messageReembedder`,
  `sessionEventAwaiter`, `deletedSessionAssetCleaner`.
- `StoredConversation` publishes `MessageEvent(ADDED)` synchronously, then persists asynchronously:
  `PERSISTED` / `PERSISTENCE_FAILED`, followed by `MessagePersistedEvent`.
- 1-1 role routing: USER goes user to agent, ASSISTANT goes agent to user. `addMessageFromTo` and `addAttributedMessage`
  handle multi-party chats (for example a seller replying inside a customer thread).
- **Session IDs:** "A session's ID is an opaque UUIDv7". Do not put meaning into it: a prefixed ID breaks
  `SessionOrder.CREATED`. This conflicts with `conversationId = businessId:customerId` (see gaps).
- Users: implement `StoredUser` with `@NodeFragment(labels = ["User", "MyUser"])` and register it via
  `persistenceManager.registerSubtype(StoredUser::class.java, listOf("User","MyUser"), MyUser::class.java)`,
  or use `SimpleStoredUser`.
- Optimistic concurrency: `@NodeStamp`, `StaleObjectException`.
- Deleting a session publishes `SessionDeletedEvent`. Attachment content cleanup is yours.
