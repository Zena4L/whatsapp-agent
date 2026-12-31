# PLAN.md — WhatsApp Order Assistant for Social Sellers

> **Instructions for the coding agent (read first, every session)**
>
> 1. Work **one phase at a time**, top to bottom. Do not start a phase until the previous phase's **Gate** is checked.
> 2. When a task is done *and verified* (tests pass / command runs / output inspected), change `- [ ]` to `- [x]` in this file.
> 3. **Gates** (🚦) need the human's sign-off. Stop, summarise results, and wait. Never tick a gate yourself.
> 4. Log every non-obvious choice in the **Decision Log** at the bottom (date, decision, why).
> 5. Never commit secrets (`.env`, API keys, Meta tokens, payment keys). Keep `.env.example` up to date instead.
> 6. Ask before anything that touches real customers, real money or Meta production settings (sending to real numbers, payment live mode, template submission, number registration).
> 7. If a task turns out wrong or unnecessary, don't delete it: strike it through (`~~task~~`) and add a note.
> 8. Prefer small commits with messages that reference the task, e.g. `P2.3: webhook signature verification`.

---

## 1. Goals

**Product goal:** Help social sellers in Ghana who sell through WhatsApp groups stop losing orders and money. An AI assistant on their WhatsApp number understands customer **text and voice notes**, turns them into structured, confirmed orders, tracks stock and payments, and gives the seller a clear daily picture, **without changing how they sell**.

**Success metrics (pilot):**
- ≥ 85% of real orders (text + voice) extracted correctly *before* customer confirmation; ≥ 98% correct after confirmation
- Median reply time to a voice note ≤ 6 s
- Zero orders lost or double-counted during a 2-week pilot
- Each pilot seller saves ≥ 30 min/day on order admin (self-reported)
- ≥ 2 of 3 pilot sellers keep using it after the pilot and say they would pay

**Non-goals (do not build):**
- Live voice calls
- Bots inside existing WhatsApp groups, or any unofficial WhatsApp library (Baileys, whatsapp-web.js, etc.): the number is the seller's business, so ban risk is unacceptable
- A general-purpose chatbot (breaks WhatsApp's AI policy). The agent stays strictly on the shop.
- A website or storefront builder
- Letting the LLM decide prices, stock or "paid" status. These always come from the database or payment webhooks.

**Core principles:**
- Everything inbound (text or voice) becomes one `NormalizedMessage`, so agent logic doesn't care which it was
- **Confirm before acting**: every order is shown back to the customer with Yes/Change buttons
- Ask only about the unclear part; never ask the customer to resend a whole voice note
- Swappable providers: `Listener` (speech), LLM roles, payment provider. Local in dev, hosted in prod, by config only.

---

## 2. Tech stack

| Layer | Choice |
|---|---|
| Language / framework | Kotlin + Spring Boot, versions from the official Embabel Kotlin template |
| Agent framework | Embabel Agent (`com.embabel.agent`), utility-planned `AgentProcessChatbot` |
| Local LLMs (dev) | Ollama: `qwen3:8b` (understanding + tools), `gemma4:e4b` (audio listening), `embeddinggemma` (embeddings) |
| Speech (dev) | Ollama `/v1/audio/transcriptions` (WAV in), using `ffmpeg` to convert Ogg/Opus → 16 kHz mono WAV |
| Database | PostgreSQL + pgvector, Flyway migrations |
| Messaging | WhatsApp Cloud API (test number first; Coexistence for pilot sellers) |
| Payments | Paystack or Moolre payment links + webhooks (decide in Phase 5) |
| Local tunnel | cloudflared or ngrok, for Meta webhooks to reach localhost |
| Observability | Embabel tracing → Langfuse (or Zipkin) |

Machine: macOS, Apple M4, 24 GB RAM. Keep loaded models ≈ 15 GB or less.

---

## Phase 0 — Environment and agent setup

- [x] **P0.1** Check for an official Embabel skill for coding agents:
  - Run `gh skill search embabel` (GitHub CLI ≥ v2.90) and `npx skills add embabel/embabel-agent --list`. Also look for a `skills/` or `.claude/skills/` folder in the `github.com/embabel` repos.
  - If an **official** skill exists (published under the `embabel` GitHub org), install it for this project (`gh skill install <repo> <skill> --agent claude-code`, or `npx skills add ...`) and note it in the Decision Log.
  - If none exists (none was found as of 2026-12-30), go to P0.2.
  - *Done 2026-12-31: no official skill. `embabel/embabel-agent` has an `embabel-agent-skills` runtime module (lets agents load skills), not a coding-agent skill. Third-party skills exist in `iromu/awesome-qwen`; not used.*
- [x] **P0.2** (only if P0.1 found nothing) Create a project skill at `.claude/skills/embabel/SKILL.md`, written from the official docs at https://hub.embabel.com: chatbots (`Chatbot`, `ChatSession`, `AgentProcessChatbot.utilityFromPlatform`, `contextId`/`conversationId`), `@Action`/`@EmbabelComponent`/triggers/`canRerun`, `@Cost`, `createObject`, `ToolishRag` + `PropertyFilter`, guardrails (`UserInputGuardRail`, `AssistantMessageGuardRail`), LLM roles config, Ollama config, testing. Keep it under ~400 lines and put longer material in `references/`. Cite doc URLs in the skill.
- [x] **P0.3** Install and check tools: JDK (version required by the template), Maven or Gradle, Docker, `ffmpeg`, `gh`, cloudflared or ngrok. Record versions in `docs/SETUP.md`.
- [x] **P0.4** Ollama: `ollama pull qwen3:8b gemma4:e4b embeddinggemma`. Set `OLLAMA_KEEP_ALIVE=30m` and `OLLAMA_MAX_LOADED_MODELS=3`. Smoke-test chat, tool calling and `/v1/audio/transcriptions` with a sample WAV.
  - *Progress 2026-12-31: `qwen3:8b` chat ✅ (via Embabel) and tool calling ✅ (correct `check_stock` call, 1.3 s). Remaining: `gemma4:e4b` pull, audio endpoint, Ollama env vars.*
  - *Audio 2026-12-31 (3 synthetic TTS notes, Ogg/Opus → 16 kHz WAV, not a real accuracy test): `/v1/audio/transcriptions` works, 0.3–0.8 s warm, but ignores the `prompt` hint and mishears place names (Madina → "tomorrow", Kasoa → "Casoa"). `/v1/chat/completions` with `input_audio` + instructions got all place names right at the same latency. Twi still weak ("Me pako" for "Me pɛ baako"; TTS voice was English). Whisper fallback not needed.*
  - *⚠️ qwen3:8b (5.1 GB) and gemma4:e4b (9.4 GB, mlx runner) evict each other; a cold gemma4 load costs ~5 s. Remaining: set `OLLAMA_MAX_LOADED_MODELS`/`OLLAMA_KEEP_ALIVE` (needs human OK + Ollama restart) and re-check co-loading.*
  - *Resolved: env vars set via `launchctl setenv` (lost on reboot) + Ollama restarted. That alone didn't stop eviction: gemma4 on the MLX runner reserves its full 131k context (~6 GB + 4 GB workspace). Sending `num_ctx: 8192` on every request fixed it: both models stay loaded (15.1 GB), warm calls 0.2–0.3 s, 0 evictions. Free memory ~21% with other apps running.*
  - If Ollama's audio endpoint doesn't work, install **whisper.cpp** (`brew install whisper-cpp` + a multilingual model) as the fallback `Listener`, so Phase 1 isn't blocked. Log which path was taken.
- [x] **P0.5** Create the project from the **Embabel Kotlin agent template**. Run its example agent against Ollama to prove the setup. Build on JDK 26 with `jvmTarget`/`release` 21; if Kotlin fails on JDK 26, first try Kotlin 2.2.x, then fall back to JDK 21.
  - *Done 2026-12-31: template builds and tests pass on JDK 26 with Kotlin 2.1.10 unchanged. Example agent ran on `qwen3:8b` via `embabel-agent-starter-ollama` (2 LLM calls, 4.7 s total). Package renamed to `com.orderassistant`.*
- [x] **P0.6** `docker-compose.yml` with Postgres + pgvector (and Langfuse optional). `.env.example` listing every needed variable.
  - *Done: `pgvector/pgvector:pg17` on host port 5434 (pgvector 0.8.7 verified). Langfuse left out for now (v3 needs ClickHouse/Redis/S3); revisit at P9.3.*
- [ ] ~~**P0.7** Meta setup: developer app, WhatsApp product, **test number**, permanent system-user token, webhook verify token. Write the steps in `docs/META_SETUP.md`. Don't register any real seller number yet.~~ *Deferred 2026-12-31 by the human (Meta account restrictions) → moved to **P2.0**. Steps are written in `docs/META_SETUP.md`.*
  - *Steps written in `docs/META_SETUP.md`; waiting on the human to do them.*
- [x] **P0.8** Add `CLAUDE.md` (or `AGENTS.md`) pointing to this plan, the Embabel skill, coding conventions and the run/test commands.
- [ ] **P0.9** Start voice-note collection early (human): consent wording from `eval/README.md` (draft it now), target ≥ 50 voice + ≥ 50 text orders by the end of Phase 1. P1.8 depends on it.
  - *Draft consent wording + format in `eval/README.md`; Twi translation and collection are the human's.*
- [x] 🚦 **Gate 0:** human confirms the environment works end to end (template agent runs on Ollama; ~~test number can send a hello-world message~~). *Human decision 2026-12-31: pass on the Ollama check alone; Meta deferred to P2.0 / Gate 2.*

---

## Phase 1 — Voice-note evaluation harness (prove the riskiest assumption first)

*Why first:* if the system can't reliably understand mixed English/Twi voice notes, nothing else matters.

- [x] **P1.1** Define the dataset format: `eval/data/<id>/{audio.ogg, meta.json}`, where `meta.json` = expected intent, items (product, variant, size, qty), delivery location/time, and language mix. Add `eval/README.md` explaining how to collect samples **with consent**.
  - *Done: format in `eval/README.md` (items use catalog `productId`). 18 synthetic samples in `eval/synthetic/` (10 voice via macOS TTS, 8 text), committed; audio generated by `eval/scripts/make-synthetic-audio.sh`.*
- [x] **P1.2** Add a small sample catalog (`eval/catalog.json`) matching the products in the samples. *(Synthetic shop for now; replace with a real seller's products when the human sends them.)*
- [x] **P1.3** Implement the `Listener` interface and `OllamaAudioListener` (ffmpeg Ogg→WAV 16 kHz mono, then `/v1/audio/transcriptions`, with model and language/prompt hints configurable). ~~Add `WhisperCppListener` as the fallback implementation behind the same interface.~~ *Not needed: Ollama audio works (P0.4).* Default `OllamaAudioListener` mode: **chat completions with `input_audio` + instructions** (catalog and place-name hints), keep `/v1/audio/transcriptions` as a configurable mode for comparison.
- [x] **P1.4** Implement `IntentExtractor` (Embabel `createObject` → `CustomerIntent` data class, JSON-schema output, catalog in context, thinking off, temperature 0).
- [x] **P1.4a** Define the **confidence score** (speech models don't return one). Combine: (1) missing or uncatalogued required fields (product/variant/qty) lower it; (2) extractor's self-rated confidence; (3) optional agreement between two listener runs. Output a 0–1 `confidence` on `CustomerIntent`. The eval scores how well it predicts correctness (P1.6).
- [x] **P1.5** CLI runner `./eval/run` that loops over samples × listener configs × extractor models and writes `eval/results/<timestamp>.csv` + a markdown summary: transcript, extracted intent, field-level correctness, confidence, and latency **per stage** (ffmpeg, listen, extract, total).
- [x] **P1.6** Scoring: order-level accuracy (all key fields right), field-level accuracy, p50/p95 latency per stage, and confidence calibration (accuracy in each band < 0.3 / 0.3–0.6 / ≥ 0.6). Unit-test the scorer.
- [x] **P1.7** Run configs: (a) `gemma4:e4b` listen + `qwen3:8b` extract; ~~(b) `gemma4:e2b` listen + `qwen3:8b`;~~ *(dropped 2026-12-31, see Decision Log)* (c) `gemma4:e4b` doing both (listen + extract in one call, or two calls on the same loaded model; avoids model swapping, see P0.4). Optional: (d) one hosted model as a ceiling reference, only if a key is available.
  - *2026-12-31, synthetic set (18 samples), after `CatalogResolver`: **(c) 94% (voice 9/10, text 8/8), voice p50 1.3 s**; (a) 83% (voice 8/10, text 7/8), voice p50 3.1 s (qwen3 extraction ~2.5 s vs gemma4 ~0.6 s). (a) via `/v1/audio/transcriptions`: 78%; (a) without vocabulary hint: 78%. (c)'s confidence separates right from wrong (17/17 correct at ≥ 0.6, the only failure below); (a)'s doesn't. Synthetic TTS voices, so not a verdict: re-run on real samples (P1.8).*
  - *Baseline before `CatalogResolver`: (a) 78%, (c) 78%. Main errors were the extractor converting sizes ("large" → XL) and quantities, not listening.*
- [ ] **P1.8** Human collects ≥ 50 real voice notes (target 100) plus ≥ 50 real text orders; re-run; write `eval/REPORT.md` with the recommendation.
  - *Run each config ≥ 3 times and report the spread: on the synthetic set, (c) scored 94% then 89% with no code change (one borderline sample, v03, flipped).*
- [x] 🚦 **Gate 1:** order-level accuracy ≥ 85% for the best config (text and voice reported separately), or the human decides how to proceed. *Human decision 2026-12-31: **provisional pass**, continue to Phase 2 and collect samples later. Working config: (c). P1.8 stays open; re-run on real samples **before starting Phase 4** and revisit the listener if voice (especially Twi) is below 85%.*

---

## Phase 2 — Core backend skeleton

- [ ] **P2.0** (moved from P0.7) Meta setup per `docs/META_SETUP.md`: developer app, test number, permanent token, app secret; `hello_world` received on the human's phone. Needed only for Gate 2; P2.1–P2.7 can be built and tested against recorded webhook fixtures first.
- [x] **P2.1** Domain model + Flyway migrations: `Business`, `Customer` (keyed by WhatsApp business-scoped user ID, phone optional), `Product`, `Variant` (size/colour, stock), `Order`, `OrderItem`, `Payment`, `MessageLog`, `AudioAsset`.
- [x] **P2.2** `/webhooks/whatsapp`: GET verification handshake plus POST handler. Return 200 fast and hand off to an async queue (in-process first, outbox table).
- [x] **P2.3** Verify the webhook signature (`X-Hub-Signature-256`). Reject on mismatch. Tests.
- [x] **P2.4** Idempotency: de-duplicate on WhatsApp message ID (Meta retries webhooks).
- [x] **P2.5** `WhatsAppClient`: send text, interactive buttons and lists, templates, audio; upload and download media; typing indicator / mark-as-read. Typed errors, retries with backoff.
- [x] **P2.6** `InboundNormalizer`: text, audio, interactive (button/list replies), image (store for later), and `context.id` (reply-to) → `NormalizedMessage`.
- [x] **P2.7** Integration test with recorded webhook fixtures (text, voice note, button reply, reply-to-product-post).
  - *Done 2026-12-31: fixtures hand-written from Meta's documented format (no Meta account yet); replace with real deliveries at P2.0. `WebhookIntegrationTest` runs the app against Postgres (Testcontainers, pgvector image) and a fake Graph API: handshake, signature rejection, store → process → log → echo, duplicate delivery logged/echoed once, failed reply retried then not repeated, status updates and unknown numbers ignored. 51 tests total. Also smoke-tested the real app against Docker Postgres (migration, handshake, signed/unsigned POST).*
- [ ] 🚦 **Gate 2:** a text sent to the test number is logged, de-duplicated and echoed back.

---

## Phase 3 — Agent brain (Embabel)

- [x] **P3.1** Session routing: `contextId = businessId`, `conversationId = businessId:customerId`. Conversation storage persisted (not in-memory).
  - *Done 2026-12-31: conversations are read from `message_log` (`MessageLogConversationFactory`, id `businessId:customerId`); no chat store, no in-memory sessions. One fresh agent process per message (`AgentRunner`) with the conversation, a `Turn` (business, customer, shop facts, draft state) and the trigger. `contextId` not used (cross-customer leak risk, gaps #6). `AgentProcessChatbot` not used: it can't pre-bind objects. Order drafts live in `conversation_state`.*
  - ⚠️ From P0.2 (see `.claude/skills/embabel/references/gaps.md`): Postgres chat persistence exists only in `embabel-chat-store` 0.7.0-SNAPSHOT (0.6.0 = Neo4j/Memgraph/FalkorDB). The store wants opaque UUIDv7 session IDs, and `findSession` looks up the agent-process ID, not our conversation ID → keep a `conversation_session` mapping table (`businessId:customerId` → session ID). Check whether a shared `contextId` can leak objects between customers before relying on it; default to a per-conversation context if unsure.
- [x] **P3.2** WhatsApp `OutputChannel` that maps agent replies to text or interactive messages.
  - *Done 2026-12-31: `WhatsAppOutbox` maps `TextReply` / `ButtonsReply` / `ListReply` (AssistantMessage subclasses) to text, button and list messages. It collects during the run and sends after it, so Embabel action retries can't double-send; replies are logged with the product/order they're about.*
- [x] **P3.3** Business context on the blackboard: profile, delivery zones/fees, policies, catalog summary.
  - *Done 2026-12-31: `ShopContext` (profile, policies, products + variants with stock, delivery zones with fees) loaded per message by `ShopRepository`. Migration V3. Dev shop seeded from `eval/catalog.json` (`DEV_SEED_CATALOG`).*
- [x] **P3.4** Actions (utility-planned, with costs): `extractIntent`, `answerProductQuestion`, `proposeOrder` (prices from DB, reserve nothing yet), `confirmOrder` (button reply → reserve stock, status CONFIRMED), `changeOrder`, `clarify` (ask only the missing field, with list buttons), `orderStatus`, `handOffToSeller`.
  - *Done 2026-12-31: `ShopActions` (@EmbabelComponent): `understand` (= extractIntent) → `TurnAnalysis` → one of proposeOrder / clarify / answerProductQuestion / orderStatus / handOffToSeller / greet, chosen by @Cost from a pure `Router`; `ButtonPress` → confirmOrder / changeOrder. Totals only in `Pricing`; confirmation reserves stock all-or-nothing and is idempotent; proposals idempotent per inbound message. Typed "yes" after a proposal confirms. List taps and one-word answers skip the LLM.*
- [x] **P3.5** Resolve "this one": map `context.id` → the product post or catalog item the customer replied to.
  - *Done 2026-12-31: `referred_product.product_retailer_id` → `product.wa_retailer_id`; a reply to one of our messages → `message_log.product_id`. The product fills items without one and is given to the extractor as context. Tested both ways in `AgentFlowIntegrationTest` (reply to our product message; message from a catalog product). Real catalog deliveries need the Meta catalog (Phase 7).*
- [x] **P3.6** Guardrails: input guardrail redirects off-topic and general-assistant requests; output guardrail blocks any price/total not produced by the pricing service and any "paid" claim without a payment record.
  - *Done 2026-12-31: `OffTopicGuardRail` (UserInputGuardRail, narrow patterns, latest message only) → polite redirect, no LLM call. `PriceClaimGuardRail` (AssistantMessageGuardRail) checked explicitly before sending any LLM-written text: every amount must be a DB price or fee, no "paid" claims; on failure a deterministic facts reply is sent. All price/total/status replies are written in code (`ReplyComposer`).*
- [x] **P3.7** LLM roles in config (`cheapest`, `best`); thinking off by default, on only for retries on unclear cases.
  - *2026-12-31: roles `cheapest` (extractor) / `best` (answers) from config (`app.agent.*-role`); thinking unset by default (Embabel sends think=false). Retry with `Thinking.withTokenBudget` when an order reads below confidence 0.3 is implemented but **not yet verified**: Embabel's fake prompt runner can't do thinking, and the live smoke test didn't hit a low-confidence order. Left open until seen working live.*
  - *Verified 2026-12-31 on the live app (own database, Ollama traffic logged through a local proxy): "I want to buy something nice for my sister" scored 0.12 → first call `think: false`, retry `think: true` (gemma4 returned 1,818 chars of thinking), then one clarifying question. Pidgin "abeg I wan buy the thing wey you post yesterday": same, 2,013 chars of thinking, ~6 s end to end with the retry. A clear order ("1 white plain t-shirt size L, deliver to East Legon") made one call with `think: false` and no retry. Ollama only gets think on/off: the token budget isn't sent (see Decision Log).*
- [x] **P3.8** Tests: action selection for representative messages; pricing never from the LLM; clarification asks exactly one question.
  - *Done 2026-12-31: `AgentFlowIntegrationTest` (13; real Embabel platform + utility planner, mocked LLM, Postgres, fake Graph API): Gate 3 flow on fixtures (typed order → buttons → CONFIRMED + stock reserved), one question per clarification with no LLM for taps/short answers, invented price replaced by DB facts, off-topic, hand-off, status, change, sold-out, "this one" (two ways). `RouterTest` (9), `GuardRailsTest` (4). 88 tests total. Live smoke test on the real app with Ollama (local Graph stand-in): question → answer, order → proposal, change, typed yes → confirmed, status, Twi order, off-topic. Eval after prompt changes: c 94%, a 89%.*
- [x] 🚦 **Gate 3:** on the test number, a typed order goes request → confirmation buttons → confirmed order in the DB. *Human decision 2026-12-31: **provisional pass** on the local results (`scripts/dev-chat.py` against the live app with Ollama, and `AgentFlowIntegrationTest` on webhook fixtures); the test number isn't set up yet (P2.0). Re-check on the real test number once Meta setup is done, together with Gate 2.*

---

## Phase S — Self-serve seller console (pulled forward, human decision 2026-12-31)

A seller signs up, connects their number, fills in a short shop profile and products, tests the assistant and switches it on. Server-rendered inside the same Spring Boot app (Thymeleaf + htmx), our own CSS, committed with the code. Approved screen flow: the "Seller console screens" canvas (sign up → connect WhatsApp → shop profile → products and delivery → test and go live). Plan and gaps: `docs/SAAS_PLAN.md`. Sellers configure data, never prompts.

- [x] **S.1** Tenant groundwork (SAAS_PLAN G1–G3): migration V4 with `whatsapp_account` (token encrypted with AES-GCM, key from env), `business.country / languages / agent_enabled / handoff_phone`; `WhatsAppClient` takes the token per phone number id (global token stays as dev fallback); country and languages filled into the extractor and answer prompts; the agent replies only for businesses with `agent_enabled`.
- [x] **S.2** Seller accounts (G5): `seller_user` table, sign up creates the business and its owner; Spring Security form login, CSRF on, webhooks stay public.
- [x] **S.3** Console screens (G6) with Thymeleaf + htmx and our own stylesheet: sign up / log in, connect WhatsApp, shop profile with live greeting preview, products and delivery (form + CSV import, G4), test chat and go live. Every console query scoped by the signed-in seller's business.
- [x] **S.4** Connect paths: "Connect with Facebook" (Embedded Signup) shown but disabled until a Meta app and Tech Provider approval exist; "We connect it with you" records a request; a manual connect form (phone number id + token) behind a flag for dev and assisted setup.
- [x] **S.5** Test chat runs the real agent without WhatsApp (replies captured, not sent); test orders are cancelled and their stock released right after, and the first confirmed test order ticks the go-live checklist.
- [x] **S.6** Tests (G7): console flows with MockMvc; two shops side by side prove no cross-tenant reads; CSV import; token encryption.
  - Verified 2026-12-31: 106 tests pass (18 new: `ConsoleIntegrationTest`, `TokenCipherTest`, `ProductCsvTest`, two test-chat/go-live cases in `AgentFlowIntegrationTest`). Walked the whole flow in a browser against local Postgres and Ollama: sign up, manual connect, profile with live preview, product and delivery area, test order proposed (GHS 475) and confirmed, stock given back, checklist 4/4, go live. Not covered: CSV upload through the browser (covered by MockMvc), the dev chat tool talking to a console-created shop (part of Gate S).
- [ ] 🚦 **Gate S:** the human signs up a new shop locally, adds products, places a test order in the test chat, switches it on, and the dev chat tool gets agent replies for that shop's number.

---

## Phase SEC — Security and tenant isolation (human decision 2026-12-31: Postgres RLS)

Every seller and every agent turn sees and changes only its own shop's data, enforced in three layers: one tenant context set by code, Spring Security method checks with per-action authorities, and Postgres Row-Level Security as the backstop. Full plan, options weighed (including Hibernate `@TenantId`) and open decisions: `docs/SECURITY_PLAN.md`. Decision 1 answered: Postgres RLS on the current `JdbcClient` code (no move to Hibernate). Decisions 2–4 are still open and block only SEC.5.

- [x] **SEC.1** Tenant context and principals: an `AgentPrincipal` for each agent turn (webhook and test chat), `@EnableMethodSecurity`, `tenant.owns(...)` checks, per-action authorities (`ORDER_MARK_PAID` for the payment webhook only; catalog, go-live and token actions for sellers and operators only).
- [x] **SEC.2** Postgres RLS: `oa_app` (subject to RLS) and `oa_platform` roles, `FORCE` RLS policies that see nothing when no tenant is set, the tenant set per transaction with `set_config(..., true)`, cross-tenant work limited to named platform classes.
  - Verified 2026-12-31 (SEC.1, SEC.2): 115 tests pass, 9 of them new (`TenantIsolationIntegrationTest`, `PlatformAccessTest`). As shop A, the app's own connection sees zero rows of shop B in every shop table, can't insert, update or delete them, and sees nothing at all with no shop set. On a one-connection pool, one shop's setting never carries into the next transaction. Sellers can't confirm orders, agents can't edit the shop or go live, and nobody acts on another shop's id. Checked on the dev database: V5 applied, login, catalog and a real test-chat order (proposed, confirmed, given back) all work.
  - SEC.7 is partly done: isolation suite and platform-access check are in. Still to do: anonymous / other-shop / missing-CSRF checks for every console endpoint.
- [ ] **SEC.3** Agent protection: rate limits per customer, business and test chat; limits on seller text that goes into prompts; append-only `audit_event`.
- [ ] **SEC.4** Login hardening: throttling and lockout, session and cookie settings, roles (owner, operator), operator login, actuator locked down.
- [ ] **SEC.5** Email verification, password reset, MFA (required for operators, step-up for sellers), passkeys. Needs an email provider (human decision).
- [ ] **SEC.6** Rotation for the token encryption key.
- [ ] **SEC.7** Tests: a two-shop isolation suite over every repository, no tenant means no rows, an architecture test for platform access, agents can't mark paid or edit the catalog, every console endpoint checked for anonymous access, another tenant and missing CSRF.
- [ ] 🚦 **Gate SEC:** the human reviews the isolation tests and tries to read another shop's data through the console, URL ids and the test chat, and can't.

---

## Phase D — Nationwide delivery (human decision 2026-12-31)

Most sellers deliver anywhere in Ghana, so a customer's place must never be "not recognised". *Human revision 2026-12-31:* a shop is either **nationwide** (orders go by bus: the shop charges a flat fee to take the parcel to the bus station, and the customer pays the bus or driver when it arrives) or delivers to **specific locations** only (its own areas, each with a fee). A nationwide shop can also list areas its own rider covers. The agent asks the buyer for their delivery address. Code turns what the customer said, or a WhatsApp location pin, into a town and region using a list of Ghana's places bundled with the app (no outside service at runtime). The LLM still only reports the words; the fee always comes from the shop's rules (hard rule).

- [x] **D.1** Ghana places list: GeoNames `GH` dump (CC-BY 4.0) turned into a bundled file by a committed script, plus a short hand-made list of neighbourhoods GeoNames lacks (East Legon, Spintex, Adum, ...); towns mapped to Ghana's 16 regions; attribution in the repo.
- [x] **D.2** Delivery rules per shop (migration V6): ~~`delivery_zone.kind` (local area or region), the shop's rule for everywhere else (`FLAT` fee, `ON_ARRIVAL`, or `NONE`)~~, and on each order the customer's words, the region, the pin and whether the fee is paid on arrival. *Rules replaced by D.7.*
- [x] **D.3** `DeliveryResolver` (pure code): local area → town lookup (spelling slips, "Adum, Kumasi", "near Accra Mall") → ~~region fee → everywhere-else rule~~ nationwide by bus or not served (D.7). Quotes use it; the price guardrail knows every fee.
- [x] **D.4** Agent: WhatsApp location pins become the nearest town; a place the shop doesn't serve gets a clear answer (where we deliver, or hand-off to the seller) instead of the same question again; proposals say when delivery is paid on arrival.
- [x] ~~**D.5** Console delivery settings: everywhere-else rule, fees per region, local areas~~; the setup checklist counts a delivery rule, not only areas. *Replaced by D.9: the human wants two plain choices.*
- [x] **D.6** Tests: resolver cases (Takoradi, Takradi, Madina, Kumasi Adum, unknown village, pin), agent flows (nationwide, paid on arrival, not served, pin), console settings.
  - *Verified 2026-12-31: 153 tests pass (38 new: `GhanaPlacesTest`, `DeliveryResolverTest`, router, normalizer, 4 agent flows, console delivery settings). Places list: 16,294 GeoNames entries (687 KB) + 75 hand-made neighbourhoods. On the live app with Ollama (own database, port 8082): a new shop with only an Ashanti fee got "Delivery to Takoradi, Western: you pay the delivery fee on arrival, total for the items GHS 450", then "actually deliver to Adum, Kumasi instead" gave GHS 45 delivery, total GHS 495, confirmed and given back; the orders kept the customer's words, region and on-arrival flag. The same question is asked at most twice, then the seller takes over. `dev-chat.py` sends pins with `/pin LAT,LNG [name]`. Not checked live: a pin through the dev chat (covered by the webhook-level test).*
- [x] **D.7** Two delivery choices per shop: `NATIONWIDE` (flat fee to the bus station on the order, bus fare paid by the customer on arrival; optional rider areas) or `SPECIFIC_LOCATIONS` (areas only). Region fees and the three-way rule removed by migration V7, which carries settings over. *(V6 was first rewritten in place, but the human's dev database had already applied it: Flyway refused the changed checksum. V6 restored byte for byte, V7 added.)*
- [x] **D.8** The agent asks for the delivery address (town and a landmark, or a location pin), keeps it on the order as the customer wrote it, and works out the town and region from it. Proposals show the station fee and say the bus fare is paid on arrival.
- [x] **D.9** Console: "Nationwide" or "Specific locations", the bus-station fee, and the areas list. Tests and a live check.
  - *Verified 2026-12-31: 153 tests pass (delivery tests rewritten for the two choices: resolver, router, 4 agent flows, console). Live with Ollama on a fresh database (port 8082): a new nationwide shop with a GHS 20 station fee; "I want 1 black air max size 42" → "What's your delivery address? ..."; "Hse 15, Anaji estates, near the Shell filling station, Takoradi" → "Sent by bus: GHS 20 to take it to the bus station, Total: GHS 470, You pay the bus or driver when it arrives". The order kept the address as written, region Western, by bus. Specific-locations replies checked by the integration tests only.*
- [ ] 🚦 **Gate D:** in the test chat the human orders with a full address in Takoradi, a Kumasi neighbourhood, an unknown village and (through the dev chat) a location pin, for a nationwide shop and a specific-locations shop, and every one gets a priced proposal or a clear answer.

---

## Phase I — Shop insights and actions (human decision 2026-12-31)

Once live, the owner sees what the bot does for them and acts on it, in the console. Screens approved as mockups (https://claude.ai/artifact/Gy4ARDyL9NNZat1JF8msH2). Human choices: insights plus actions, charts drawn on the server as SVG, lost-sales insights, CSV export, customer tags and notes, daily WhatsApp summary.

- [x] **I.1** Capture (migration V8): one `conversation_turn` row per bot turn (intent, route, products, why it asked again), an `order_event` per status change (backfilled for old orders), `message_log.sent_by`, `customer.bot_paused_until`, tags and notes. The bot stays silent for a customer the seller took over. *Verified 2026-12-31: `AgentFlowIntegrationTest` (turn rows with intent/route/products, STOCK detail on a sold-out ask, order events by actor, `sent_by`, paused chat gets no reply), `TenantIsolationIntegrationTest` (RLS on the new tables).*
- [x] **I.2** `Period` (shop time zone, previous period), `InsightsRepository` (tenant-scoped SQL aggregates), `SvgCharts` (bars, line, funnel, heatmap), with unit tests. *Verified 2026-12-31: `PeriodTest`, `SvgChartsTest`, `InsightsRepositoryIntegrationTest` (every query on a known shop: test chat left out, cancelled-after-confirm still confirmed, funnel narrows, other shop refused).*
- [x] **I.3** Overview page: KPIs against the previous period, charts, needs-attention panel; `/console` opens it once the shop is live. *Verified 2026-12-31: `OverviewTest`, `ConsoleIntegrationTest` (a live shop opens on Overview, own numbers only, no inline styles; empty shop renders), and in the browser on a scratch database with `scripts/seed-insights-demo.py` data at phone and desktop widths. Full suite 181/0/0.*
- [x] **I.4** Conversations: inbox, chat with what the bot understood, take over / hand back, reply inside WhatsApp's 24-hour window, resolve hand-offs. *Verified 2026-12-31: `ChatViewTest` (chips, bubbles, inbox tags, 24-hour window), `ConsoleIntegrationTest` (inbox hides test chats; take over, reply through the fake Graph API logged as SELLER, hand back closes hand-offs; no send outside the window; another shop's chat is 404; CSRF required), and in the browser on demo data at desktop and phone widths.*
- [x] **I.5** Orders: status tabs and filters, detail with history, mark out for delivery / delivered, cancel with stock release, record a payment the seller received, optional customer notice inside the 24-hour window. *Verified 2026-12-31: `OrdersViewTest` (refs, payment badges, history, amount parsing), `ConsoleIntegrationTest` (tabs and another shop's order is 404; out for delivery → delivered lowers stock, seller cancel releases the reservation, manual payment makes it part paid, notice sent through the fake Graph API as SYSTEM), full suite 195/0/0, and in the browser on demo data at desktop and phone widths (marked out for delivery, recorded a part payment).*
- [x] **I.6** Customers: list with filters, detail with timeline, tags and notes. *Verified 2026-12-31: `CustomersViewTest` (tag clean-up, badges, one history of messages, order steps and hand-offs), `ConsoleIntegrationTest` (list hides test chats and other shops; ordered / asked-only / tag filters; tags saved and added from suggestions; notes added and deleted; another shop's customer and notes are 404; CSRF required), full suite 199/0/0, and in the browser on demo data at desktop and phone widths (tagged a customer, added a note, filtered by tag).*
- [x] **I.7** Insights: sold-out demand, asked-for-but-not-sold, areas not served, hand-off reasons, unconfirmed prices with a follow-up message. *Verified 2026-12-31: `InsightsPageTest` (sold-out labels and missed-sales estimate, follow-up only inside the window, wording), `ConsoleIntegrationTest` (lost demand from turns, another shop's demand and carts hidden; follow-up sends the price with Yes / Change buttons through the fake Graph API, logged as SYSTEM, bot keeps the chat; nothing sent outside the window or for a price no longer waiting; another shop's order is 404; CSRF required), full suite 203/0/0, and in the browser on demo data at desktop and phone widths (Follow up not pressed there: the scratch app holds the real token).*
- [x] **I.8** CSV exports (customers, orders, lost demand) for the chosen period. *Verified 2026-12-31: `ExportsTest` (RFC 4180 quoting, formula-looking text made inert, BOM and CRLF, one row per order line, phone and file-name format), `ConsoleIntegrationTest` (only this shop's real customers, period filter, lost demand, `no-store`, sign-in required), full suite 209/0/0, and the three downloads fetched from the demo app (file names, UTF-8 BOM, contents).*
- [x] **I.9** Daily summary: text written in code, shown on Overview; scheduled WhatsApp template send behind a flag (template submission is the human's step). *Verified 2026-12-31: `DailySummaryTest` (wording, one-line template values, phone to WhatsApp id, due once a day in the shop's own clock), `ConsoleIntegrationTest` (Overview card with this shop's numbers only; profile switch saved, CSRF required; `runDue` sends one `daily_summary` template to the seller's phone through the fake Graph API and nothing on the second run), `PlatformAccessTest` (the one new cross-shop read is listed), full suite 214/0/0, and the Overview card and profile switch in the browser. Not sent for real: `SUMMARY_ENABLED` stays false until the human submits the template (docs/META_SETUP.md section 5) and Meta approves it.*
- [x] **I.10** Synthetic demo data script, tests (tenant isolation, flows), live check, docs. *Verified 2026-12-31: `scripts/seed-insights-demo.py` clears and re-seeds a shop (70 customers, 40 orders); tenant isolation: RLS on the V8 tables (`TenantIsolationIntegrationTest`), a 404 for another shop's chat, order, customer, note and cart in each page's test, and a new test that every Phase I repository and send method refuses another shop's id even when called directly; full suite 215/0/0. Live check with the real agent (local Ollama) through `dev-chat-app.sh` on a scratch database: the bot answered and the chat showed what it understood; after Take over the next customer message got no reply ("Bot paused" in the log); the console reply reached dev-chat; after Hand back the bot answered again. Docs: MANUAL_TESTING.md "Shop pages (Phase I)", CLAUDE.md commands and conventions, META_SETUP.md section 5.*
- [ ] 🚦 **Gate I:** the human checks every page with demo data and a live dev-chat session.

---

## Phase 4 — Voice notes in production flow

- [ ] **P4.1** Audio path: download media → store `AudioAsset` (file + sha256) → `Listener` → `NormalizedMessage(modality=VOICE_NOTE, confidence)`.
  - *2026-12-31, in progress (pulled forward so the seller can test voice): WhatsApp voice notes are downloaded with the shop's token and listened to by `VoiceNotes` (gemma4, the shop's products and areas as hint); the transcript goes on `audio_asset` (with sha256 and size) and into `message_log.text`, and the turn reads it like typed text. A note with no usable speech gets "send it again or type". The console test chat has a record button that goes through the same path. **Still open:** storing the audio file itself (needed by P4.5) and putting the confidence on `NormalizedMessage`, so P4.1 stays unticked. Live check on synthetic notes: correct orders, Pidgin question answered, tone refused, listen 0.5–1.5 s, turn ~4.7 s. Eval unchanged (a 8/10, c 9/10 voice; text 8/8).*
- [ ] **P4.2** Confidence policy (score defined in P1.4a, thresholds tuned from P1.6 calibration): ≥ 0.6 normal confirm; 0.3–0.6 show the understanding and ask; < 0.3 politely ask to type or resend. Thresholds configurable.
- [ ] **P4.3** Typing indicator sent immediately on audio receipt; measure end-to-end latency per message.
- [ ] **P4.4** Long notes (> 30 s) and multi-item notes handled; confirm all items in one summary.
- [ ] **P4.5** Seller can see the transcript and play the audio attached to each order (simple admin page or API).
- [ ] **P4.6** (Optional) Voice reply: TTS → Ogg/Opus mono → send with `voice: true`, only when the customer prefers voice.
- [ ] 🚦 **Gate 4:** 10 real voice notes on the test number produce correct confirmed orders, median reply ≤ 6 s.

---

## Phase 5 — Payments and order lifecycle

- [ ] **P5.1** Decide the payment provider (Paystack vs Moolre): fees, mobile-money support, payout speed, API quality. Log the decision.
- [ ] **P5.2** Payment link per confirmed order; webhook endpoint with signature verification; mark `PAID` / `PART_PAID` **only** from the webhook.
- [ ] **P5.2a** Part-payment rules: when `PART_PAID`, send a new link for the balance (or reuse the same link if the provider supports partial amounts), tell the customer the remaining amount from the DB, and show the balance in the seller's unpaid list. Decide whether delivery is allowed before full payment (seller setting, default no).
- [ ] **P5.3** Customer says "I've paid" → acknowledge, check provider status, never mark paid manually; the seller can confirm cash or transfer from their side.
- [ ] **P5.4** Order states: `PENDING_CONFIRMATION → CONFIRMED → PAID/PART_PAID → OUT_FOR_DELIVERY → DELIVERED / CANCELLED`, with stock reserved and released correctly.
- [ ] **P5.5** Message templates (utility): order confirmed, payment received, payment reminder, goods arrived/out for delivery. Draft in `docs/TEMPLATES.md`; **ask before submitting** to Meta.
- [ ] 🚦 **Gate 5:** a test-mode payment flips an order to PAID through the webhook, and the customer and seller both get notified.

---

## Phase 6 — Seller-side assistant

- [ ] **P6.1** Recognise the seller's own number(s) as `SELLER` role; route to seller actions.
- [ ] **P6.2** Forwarded customer message / screenshot / voice note → logged as an order on the customer's behalf (with confirmation to the seller).
- [ ] **P6.3** Commands in plain language: "who hasn't paid from Saturday?", "mark Kofi paid cash", "how many size 42 left?", "add 10 black size 40".
- [ ] **P6.4** Daily summary at a configurable time: orders, revenue, unpaid, deliveries due, low stock. *(Built in I.9 as a console card plus template send; sending needs the template approved.)*
- [ ] **P6.5** Bulk reminder: "remind all unpaid" → template sends, after the seller confirms the list.
- [ ] 🚦 **Gate 6:** the human, playing the seller, runs a full day on the test number using only WhatsApp.

---

## Phase 7 — Multi-tenant onboarding and knowledge

- [ ] **P7.1** Tenant isolation everywhere (every query scoped by `businessId`; tests prove no cross-tenant reads).
- [ ] **P7.2** Embedded Signup with **Coexistence** so sellers keep the WhatsApp Business app. Store tokens encrypted.
- [ ] **P7.3** Detect when the seller replies from their phone in a chat → pause the agent for that conversation (configurable timeout). Confirm the exact webhook events in Meta's docs first.
- [ ] **P7.4** Catalog onboarding: import from CSV or from the seller sending photos + prices on WhatsApp; product codes for tap-to-order links (`wa.me/<number>?text=<CODE>`).
- [ ] **P7.5** (Note from P0.2: `embabel-agent-rag-pgvector` isn't aligned with 1.5.6; use `SpringVectorStoreVectorSearch` over Spring AI's pgvector store, which filters on `businessId` natively.) Business knowledge base (policies, FAQs, delivery info) → pgvector via `ToolishRag`, scoped with `PropertyFilter.eq("businessId", ...)`.
- [ ] **P7.6** Cost controls: message-count dashboard per business (WhatsApp charges per message beyond the free tier) and LLM token usage via Embabel cost tracking.
- [ ] 🚦 **Gate 7:** two businesses run side by side on separate numbers with no data leakage.

---

## Phase 8 — Pilot (2–3 real sellers, 2 weeks)

- [ ] **P8.1** Consent and privacy notice for sellers and their customers; data retention policy; check Ghana Data Protection Commission registration requirements (log the outcome).
- [ ] **P8.2** Onboard pilot sellers (with the human present). Keep a manual fallback: the seller can always reply themselves.
- [ ] **P8.3** Metrics dashboard: orders captured, extraction accuracy (seller corrections = errors), clarification rate, reply latency, payment match rate, messages per order. *(Seller-facing part built in Phase I.)*
- [ ] **P8.4** Daily review of failures → add them to the eval set (Phase 1 harness) → fix → re-run evals.
- [ ] **P8.5** End-of-pilot interviews: time saved, trust, what's missing, willingness to pay and preferred pricing (subscription vs per-transaction).
- [ ] 🚦 **Gate 8:** success metrics in §1 met, or a written pivot or iterate decision.

---

## Phase 9 — Production readiness

- [ ] **P9.1** Swap to hosted models via config (re-run the eval harness on them first) or a GPU host; keep Ollama for dev.
- [ ] **P9.2** Deploy (container, managed Postgres, backups, secrets manager, HTTPS webhook endpoint).
- [ ] **P9.3** Observability and alerts: webhook failures, Cloud API errors, payment webhook failures, latency SLO.
- [ ] **P9.4** Meta: business verification, Tech Provider requirements, display names, template approvals.
- [ ] **P9.5** Billing for sellers (chosen pricing model) + simple seller dashboard. *(Dashboard built in Phase I.)*
- [ ] **P9.6** Security review: token encryption, signature checks, rate limits, audit log, data export and delete per seller.
- [ ] 🚦 **Gate 9:** ready to onboard paying sellers.

---

## Decision Log

| Date | Decision | Why |
|---|---|---|
| 2026-12-30 | Drop live calls; voice notes only | Calling needs an API-only number (no Coexistence) and real-time media infrastructure; voice notes cover the real behaviour |
| 2026-12-30 | No bots in existing WhatsApp groups | Official Groups API is capped at 8 participants and only for API-created groups; unofficial libraries risk banning the seller's number |
| 2026-12-30 | Local Ollama models for dev (`qwen3:8b`, `gemma4:e4b`, `embeddinggemma`) | Free, private, fits a 24 GB M4; swap to hosted via config later |
| 2026-12-31 | Project lives in its own repo `~/Desktop/whatsapp-order-assistant` | Unrelated to other work; clean history |
| 2026-12-31 | Plan review: added whisper.cpp fallback (P0.4/P1.3), confidence definition (P1.4a), per-stage latency (P1.5/P1.6), early data collection (P0.9), part-payment rules (P5.2a) | Close gaps found before starting |
| 2026-12-31 | No official Embabel coding skill → wrote `.claude/skills/embabel/` from v1.5.6 docs + source | P0.1 found none; pinned to the template's Embabel version |
| 2026-12-31 | Don't use `embabel-agent-capabilities` `Transcription` for the Listener (for now) | Needs Java 22+ (template is 21), WAV only, example model English-only; our `Listener` calls Ollama / whisper.cpp directly |
| 2026-12-31 | Build with the installed JDK 26 (Temurin 26.0.2), targeting Java 21 bytecode; install JDK 21 only if the P0.5 build fails | Avoid a second JDK unless it's needed. Risk: template's Kotlin 2.1.10 may not run on JDK 26, so bump to Kotlin 2.2.x (what Embabel 1.5.6 builds with) if it fails |
| 2026-12-31 | Local ports: app 8081, Postgres 5434 | 8080/5433 already used by BetCrawler on this machine |
| 2026-12-31 | Base package `com.orderassistant`, artifact `whatsapp-order-assistant` | Replace template placeholders before real code lands |
| 2026-12-31 | Listener default: Ollama `/api/chat` with the base64 WAV in `images` + instructions, not `/v1/audio/transcriptions` (smoke test used `/v1/chat/completions` with `input_audio`; same model path) | Smoke test: the transcription endpoint ignored hints and misheard place names; chat with instructions got them right at the same latency |
| 2026-12-31 | Always send `num_ctx` (default 8192, configurable) on every Ollama request | Without it gemma4 (MLX runner) reserves 131k context and evicts qwen3, costing 3–5 s per swap |
| 2026-12-31 | Defer Meta setup (P0.7 → P2.0); Gate 0 passed on the Ollama check alone | Human hit Meta account restrictions; Phase 1 doesn't use WhatsApp, and Phase 2 can be built against recorded webhook fixtures until Gate 2 |
| 2026-12-31 | LLM reports sizes as said; `CatalogResolver` (code) maps them to catalog spellings and cleans `"null"` strings | qwen3 mapped "large" → XL and "extra large" → XXL; deterministic mapping lifted (a) 78% → 83% and (c) 78% → 94% |
| 2026-12-31 | Use 8k-context Ollama aliases (`ollama/*.Modelfile`) for all models | Embabel 1.5.6 doesn't pass `num_ctx`; without it gemma4 reserves 131k context and evicts qwen3 |
| 2026-12-31 | Scoring: order-level = intent + items (product, variant, size, qty); location field-level only; delivery time not scored | Time is free text ("tomorrow afternoon") and needs a date resolver before it can be scored fairly |
| 2026-12-31 | Removed the template's demo agent and shell commands | Gate 0 passed; keeps the codebase to project code |
| 2026-12-31 | Drop eval config (b) `gemma4:e2b` | Its purpose was speed/memory, already solved: (c) replies in 1.3 s and the 8k aliases stopped evictions. A smaller model would likely be worse on accents and Twi. Revisit only if real samples show e4b too slow or heavy |
| 2026-12-31 | Gate 1 passed provisionally (human); Phase 2 starts before real samples | Phase 2 (webhook, DB, idempotency, client) is needed whatever the voice results; real-sample eval must happen before Phase 4 |
| 2026-12-31 | Database access with Spring `JdbcClient` + plain SQL (Flyway), not JPA | Every query visible and easy to scope by `business_id` (P7.1); no JPA plugins for Kotlin data classes |
| 2026-12-31 | Webhooks: store raw payload in `webhook_event`, reply 200, process with an in-process poller | Meta retries slow webhooks; DB-backed inbox survives restarts (P2.2) |
| 2026-12-31 | Inbound messages unique on wamid; `handled_at` marks success, so a failed handler is retried but a finished message never re-runs | At-least-once handling without duplicate replies (P2.4) |
| 2026-12-31 | Customer key = business-scoped user id if Meta sends one (`user_id` / `from_user_id`), else `wa_id`; phone optional | PLAN P2.1; exact field names unconfirmed until real deliveries (P2.0) |
| 2026-12-31 | Removed `embabel-agent-starter-shell`; the app is a web service (port 8081) | An interactive console doesn't belong in a server/container; eval runs via its own profile |
| 2026-12-31 | Review fix: inbox events are claimed with a lease (`locked_until`, single UPDATE ... SKIP LOCKED) and each inbound message is claimed (`claimed_until`) before its handler runs | The old SELECT ... FOR UPDATE ran in its own short transaction, so the lock was gone before processing; two workers could reply twice |
| 2026-12-31 | Review fix: failed events retry with exponential backoff (`next_attempt_at`, 5 s doubling, 8 attempts ≈ 10 min), FAILED logged at ERROR | Immediate retries used up all attempts in a ~10 s outage and lost the message silently |
| 2026-12-31 | Review fix: a message send is retried only when Meta certainly didn't accept it (rate limit, 5xx, connection never opened); a timed-out send throws `WhatsAppDeliveryUnknownException` and the message is marked handled without retry | Retrying a POST whose response timed out can deliver the same reply many times. At-most-once for ambiguous sends; Phase 3 should add an outbox |
| 2026-12-31 | `.env` is loaded by `scripts/run-app.sh` (shell `source`), not by Spring | Spring Boot doesn't read `.env`; loading it as a properties file would keep `# comments` inside values |
| 2026-12-31 | App's extractor role (`cheapest`) defaults to `gemma4-e4b-8k`; `best` stays `qwen3-8b-8k` until Phase 3 tests tool calling | Matches the provisional Gate 1 choice, config (c) |
| 2026-12-31 | Human decision: start Phase 3 with Gate 2 open (no Meta test number yet) | Same approach as Gate 1: build and test against fixtures; Gate 2 and Gate 3 both need the test number |
| 2026-12-31 | Conversation storage = `message_log` read as Embabel conversations (custom `ConversationFactory`), not embabel-chat-store | Chat store's Postgres support is an unreleased snapshot built against 1.5.3; every message is already in `message_log`, so no second store and nothing in memory |
| 2026-12-31 | One agent process per inbound message via `AgentPlatform.createAgentProcess` + `UtilityInvocation.createPlatformAgent()`, not `AgentProcessChatbot` | The chatbot can't pre-bind the business/customer/shop context; a fresh process per message also survives restarts and needs no session registry (gaps #5) |
| 2026-12-31 | Routing decided by a pure `Router`; each route action's @Cost is 0 for its route, 1 otherwise | Keeps the utility planner (P3.4) while making action choice deterministic and unit-testable; the LLM only extracts and writes answers |
| 2026-12-31 | Every action returns a result object (`TurnAnalysis`, `TurnHandled`); none returns Unit | A trigger fires on the last blackboard object; ending on `TurnHandled` (which triggers nothing) stops the process after exactly one reply |
| 2026-12-31 | Replies are collected by the OutputChannel and sent after the agent run | Sends never happen inside an action, so Embabel action retries or a failed run can't send twice; a failed run sends nothing and the event retries |
| 2026-12-31 | Order drafts and the last question asked are kept in `conversation_state` (24 h); list taps and one-word answers fill them in code | Multi-turn clarification without relying on the LLM to remember; fewer LLM calls |
| 2026-12-31 | Proposal = `PENDING_CONFIRMATION` order (older pending ones cancelled), idempotent per inbound message; confirm reserves all lines or none | Event retries can't create duplicate orders or double-reserve; only the latest proposal can be confirmed |
| 2026-12-31 | Changes to a confirmed order hand off to the seller in Phase 3 | Releasing/re-reserving stock on confirmed orders is out of scope until the seller view (Phase 6) |
| 2026-12-31 | Extractor prompt: PLACE_ORDER only with buying words; changes are CHANGE_ORDER; "where/when is my order" is ORDER_STATUS | Live test: gemma read "do you have it in blue? how much?" as an order. After the change: eval c 94%, a 89% (from 83%) |
| 2026-12-31 | Missing colour/size in a re-stated item is kept from the draft; a colour named in the item's words ("the blue one") is used when the model leaves it null | Live test: the model dropped the colour when the customer said "2 of the blue one, size large" |
| 2026-12-31 | Keep `thinking-budget` in config even though Ollama ignores it | Verified on the live app: Embabel sends Ollama only `think: true`; the token budget isn't passed on. The retry still works and adds a few seconds. The setting matters for hosted models later (P9.1). |
| 2026-12-31 | Human decision: Gate 3 passed provisionally without the Meta test number | Meta setup (P2.0) is on hold. The same flow (typed order → buttons → CONFIRMED + stock reserved) works on the live app through the local fake WhatsApp and in the integration test. Re-check on the real number with Gate 2. |
| 2026-12-31 | Human decision: build the self-serve seller console (Phase S) before payments | The human wants the SaaS shape first. Payments are per business anyway, so Phase 5 builds on the tenant groundwork. |
| 2026-12-31 | Human decision: tenant isolation with Postgres Row-Level Security, not Hibernate `@TenantId` | We don't use Hibernate; our stock and queue SQL is hand-written, which `@TenantId` would not filter. RLS applies to every query path, now and if JPA comes later. See docs/SECURITY_PLAN.md. |
| 2026-12-31 | One pool, role switching instead of two data sources: connections run as `oa_app` (`SET ROLE` at connect); platform work does `SET LOCAL ROLE oa_platform` for one transaction | One transaction manager, no cross-pool transactions. Nested platform calls join the open platform transaction. `PlatformAccessTest` limits who can use it. |
| 2026-12-31 | Shop set per transaction in the transaction manager (`prepareTransactionalConnection`), and a transaction without a shop is refused | Transaction-local `set_config` can't leak through the pool. Forgetting the shop fails loudly instead of reading nothing silently; outside a transaction RLS shows no rows. |
| 2026-12-31 | Flyway runs as the database owner on its own connection; the app's login must be granted `oa_app` and `oa_platform` in production | Migrations need DDL rights; the app doesn't. In dev and tests the login is a superuser, so `SET ROLE` works without grants. |
| 2026-12-31 | Console: strict Content-Security-Policy (own scripts and styles only), CSRF token sent to htmx from a meta tag by `console.js` | No inline scripts or styles anywhere, so a stored product name can't run code in a seller's browser. |
| 2026-12-31 | Shop counts as connected when it has a `whatsapp_account` row; connecting also sets `business.whatsapp_phone_number_id` | Webhook routing stays on the existing column; one number can belong to one shop only (checked in a transaction). |
| 2026-12-31 | Test chat runs the turn inside the HTTP request (htmx shows "typing") instead of through the webhook queue | Simpler, and the seller waits for the reply anyway. Replies go through a capture `MessageSender`, so nothing can reach WhatsApp. |
| 2026-12-31 | CSV import matches existing products by name (case ignored) and updates them; the file's spelling wins | Lets sellers re-upload the same sheet to change prices and stock without duplicates. |
| 2026-12-31 | Console is server-rendered with Thymeleaf + htmx, in the same app | Human choice over Vaadin: no Node build or separate frontend, closest to the approved screens, and the frontend is committed with the backend. |
| 2026-12-31 | Console uses our own CSS, not the organization's design system | Human decision: the repo is public and the frontend must be committed with the code, so no third-party design-system code or assets. The approved canvas is the layout reference only. |
| 2026-12-31 | Test-chat orders are cancelled and their stock released right after the turn | A seller trying their assistant must not lock real stock. The first confirmed test order is recorded on the business for the go-live checklist. |
| 2026-12-31 | Human decision: nationwide delivery (Phase D) before payments | Live test: a shop with no delivery areas asked "Where should we deliver to?" forever. Most Ghanaian sellers deliver anywhere, by rider in town and by bus parcel elsewhere. |
| 2026-12-31 | Places from a bundled GeoNames list (CC-BY 4.0) plus a hand-made neighbourhood list, not a geocoding API | Region-level fees only need town → region. Nothing leaves the app at runtime, so customer addresses aren't sent to Google; free; works offline in tests. Google or road distances can come later if sellers want fees by distance. |
| 2026-12-31 | Same-name towns: the one with the larger population wins | GeoNames has many villages sharing a city's name ("Kumasi" in Volta, population 0). A customer saying "Madina" means Madina in Accra, listed as an alternate name of a town of 100k. |
| 2026-12-31 | The same clarifying question is asked at most twice in a row; the third time the seller takes over | Stops loops like the one seen live, whatever the cause (an unreadable place, a sold-out choice picked again). |
| 2026-12-31 | ~~Shops default to "delivery fee paid on arrival" for places they haven't priced~~ | *Superseded by the next row.* |
| 2026-12-31 | Human revision: a shop is nationwide (flat fee to the bus station + bus fare paid on arrival) or specific locations; new shops start nationwide with a GHS 0 station fee; region fees dropped | Matches how sellers work: they drop the parcel at the station, the customer pays the driver. Two plain choices instead of three rules and 16 region fees. Region and town are still worked out and kept on each order for the seller. |
| 2026-12-31 | Never edit a migration once any database may have run it; add a new one | Rewriting V6 broke the human's dev database (Flyway checksum mismatch). Restored V6 exactly and added V7. |
| 2026-12-31 | The agent asks for a delivery address, not an area, and the order keeps it as written | The seller or rider needs the address; the town and region come from it in code. A short reply that names a known place is taken without the LLM. |
| 2026-12-31 | Human decision: Phase I (shop insights and actions) next; integrations on hold | The owner needs value from the console once live; WhatsApp test number setup is blocked by Meta's device check. |
| 2026-12-31 | Charts drawn on the server as SVG, no JS chart library | Human choice: works with htmx, light on cheap phones, styled by our CSS. |
| 2026-12-31 | Insight metrics defined once (contacted, confirmed from order history, conversion, reply time, abandoned cart > 2 h); test customers always excluded | Every page and the daily summary must agree. A confirmed order later cancelled still counts as confirmed, but not as revenue. |
| 2026-12-31 | Order history backfilled from `created_at` / `updated_at` for orders placed before V8 | The only history we have; exact for orders that changed once. Turn details (intent, products) start with V8. |
| 2026-12-31 | A taken-over chat goes back to the bot after 24 h without a seller reply, or when the seller hands it back | A forgotten takeover must not leave customers unanswered. |
| 2026-12-31 | The seller replies from the console only inside WhatsApp's 24-hour window; outside it needs a template | WhatsApp rule; the page says why the box is closed. |
| 2026-12-31 | The seller can record a payment they received (cash, MoMo outside the app) as provider `MANUAL` | A human decision, not the LLM's, so the hard rule holds; P5.3 already planned it. |
| 2026-12-31 | The daily summary is sent only as an approved template, and stays off until one is configured | Business-initiated WhatsApp messages need templates; submitting one is the human's step. |
| 2026-12-31 | The chat-to-order funnel is cumulative: someone who confirmed also counts as priced, started and interested | Customers skip steps (a voice note can go straight to a price); a cumulative funnel always narrows and reads honestly. |
| 2026-12-31 | Reserved stock becomes sold (stock and reserved both drop) when the seller marks an order delivered; a cancel before delivery gives the reservation back | Stock only leaves the shelf when it leaves the shop; matches how sellers count. |
| 2026-12-31 | "Paid" on the seller pages is worked out from the payments recorded, not from the order status | Keeps the hard rule: only a payment row (webhook or the seller's own manual entry) says money arrived. |
| 2026-12-31 | Test-chat customers are left out of every insight, list and export | They're the seller's own trials, not demand. |
| 2026-12-31 | People and orders share one axis on the daily chart | Orders can't outnumber people; a second unlabelled scale made the line look bigger than the bars. |
| 2026-12-31 | Insight queries allow `INSIGHTS_VIEW` or `ROLE_SYSTEM` | The daily-summary job runs as the shop's system identity, never as a seller. |
| 2026-12-31 | htmx requests are never saved as the page to return to after login; an htmx call without a session gets 401 + `HX-Redirect` to the login page | A background poll after the session ended had become the post-login page (a bare fragment). |
| 2026-12-31 | Order notices the seller ticks (on its way, delivered, cancelled, payment received) are logged as SYSTEM and do not take the chat over from the bot | They are status updates written by `ReplyComposer`, not a conversation; pausing the bot for 24 h after a payment receipt would leave the customer's next question unanswered. |
| 2026-12-31 | Customer tags are free text on `customer.tags`, cleaned in code (trimmed, duplicates ignoring case dropped, at most 10 of 24 characters); notes can be deleted by anyone in the shop | No tag table to manage for a one-person shop; suggestions come from tags already used. Notes are the shop's, not one seller's. |
| 2026-12-31 | The abandoned-cart follow-up resends the price with the proposal's own Yes / Change buttons, as SYSTEM, without taking the chat over | A tap then confirms through the bot's normal button path, with stock checked at that moment; text alone would need the LLM to read "yes". |
| 2026-12-31 | Lost demand groups what customers said ignoring case but shows the latest spelling; the missed-sales figure is one sale per person at today's price, labelled as an estimate | Lowercasing everything turned sizes like "M" into "m". The estimate is to rank what to restock, not to report. |
| 2026-12-31 | CSV exports: UTF-8 with BOM, money as plain numbers (450.00), phones as "233 20 002 9901", any cell starting with = + - @ prefixed with a quote, `Cache-Control: no-store` | Excel reads the BOM; spaces stop phones becoming 2.33E+11; customer-written names and mentions must never run as spreadsheet formulas (CSV injection). |
| 2026-12-31 | The daily summary covers the shop's day so far (sent at the seller's chosen hour, default 20:00), goes to the hand-off phone as a Utility template, and is claimed per local day before sending (given back if WhatsApp refuses) | An evening note about today is what a seller acts on; templates are required outside the 24-hour window; claiming first stops double sends if two app instances run. The due-shops read is the only cross-shop query and is in the `PlatformAccessTest` list. |
| 2026-12-31 | P4.1 voice notes reuse the eval's listener (gemma4 via Ollama chat) with the shop's products and areas as hint; the transcript is copied into `message_log.text` so history, inbox and test chat read it like text; the audio file is not stored yet | One path for WhatsApp and the test chat; storing customers' audio waits until P4.5 needs it |
| 2026-12-31 | Listener prompt: "reply exactly [no speech]" when nothing is said, the hint is "for spelling only", and no example phrases | Seen live: a tone, noise or silence came back as an order made of the hint's products, and any example phrase ("2 black sneakers", "I want 3") was copied into silent notes. A separate yes/no speech check was tried and dropped: it said "no" to 5 of 10 real samples. "Write numbers as digits" was dropped too (it turned "bob, 12 inch" into "112 inch") |
| 2026-12-31 | "Two" heard as "to" is fixed in the extractor prompt ("to"/"too" straight before a product or colour means 2, "for" means 4), not in the listener | The listener can't tell them apart; the extractor reads the whole sentence. Checked live that "I want to go to Madina" is not changed |
| 2026-12-31 | Code review: the login page only remembers a real page visit (GET, `Accept: text/html`, not htmx) as "where to go after login", and the console serves `/favicon.svg` | A browser's own `/favicon.ico` request was saved over the page the seller opened, so logging in landed on `/favicon.ico?continue` with an error |
| 2026-12-31 | A manual payment above what the order still owes is refused, as is a payment on an order that isn't confirmed yet; both are checked under the order's row lock | A typo (an extra 0) would otherwise show a customer as over-paid and skew "unpaid" and revenue figures |
| 2026-12-31 | Removing an option (colour/size) that past or open orders still use retires it (`variant.active = false`, stock = reserved) instead of deleting it; adding it back reactivates the same row (V9) | Deleting broke the order lines that point at it; retired options are never offered or reserved |
| 2026-12-31 | A stock box the seller changes is applied as a difference from what the page showed (`stock + (wanted - shown)`, never below reserved); a form without the shown value sets the number as typed | An order delivered or confirmed while the page was open was otherwise undone by the save |
| 2026-12-31 | CSV import: a blank stock cell leaves existing stock alone (new products start at 0); prices must be a plain number with an optional currency | A blank cell used to wipe stock to 0, and "2 for 100" was read as GHS 2 |
| 2026-12-31 | Voice notes: a failed download or an unreachable listener fails the turn so the webhook event retries; only "[no speech]" (or nothing) gets the "couldn't make out" reply. A retry reuses a saved transcript. Media is capped while downloading (`app.voice.max-bytes`) | Telling a customer their clear note was unclear because Ollama was restarting is worse than answering a little later |
| 2026-12-31 | Webhook events count an attempt when they are claimed, not when they finish; webhook bodies over `app.webhooks.max-body-bytes` (1 MB) get 413 | An event that crashed its worker every time was retried forever; bodies were read into memory without a limit |
| 2026-12-31 | Demo/dev-chat customers use `23300xxxxxxx` numbers, and the seed script's `--clear` only matches those | `2332000…` is a real Vodafone Ghana range, so `--clear` could have deleted real customers if run on the wrong database |
| | | |
