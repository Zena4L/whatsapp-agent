# CLAUDE.md

**ChatCounter**: a WhatsApp order assistant for social sellers in Ghana. It understands customer text and voice notes, turns them into confirmed orders, tracks stock and payments.

## Read first, every session

1. **[PLAN.md](PLAN.md)**: the work plan. Follow its agent instructions at the top: one phase at a time, tick tasks only when verified, never tick a 🚦 gate, log non-obvious choices in its Decision Log.
2. **Embabel skill** (`.claude/skills/embabel/`): use it for any Embabel code. It's pinned to Embabel 1.5.6. `references/gaps.md` lists what the docs don't cover; check the source before relying on those areas.
3. **[docs/SETUP.md](docs/SETUP.md)**: tool versions and local setup.

## Hard rules

- The LLM never decides prices, stock or "paid" status. Those come from the database or payment webhooks.
- The agent stays on the shop. No general-assistant behaviour (WhatsApp AI policy).
- Official WhatsApp Cloud API only. No unofficial libraries (Baileys, whatsapp-web.js, ...).
- Never commit secrets (`.env`, tokens, keys). Add new variables to `.env.example`.
- Never commit real customer data. `eval/data/` (voice notes) is git-ignored.
- Ask the human before anything touching real customers, real money or Meta production settings.

## Stack

Kotlin 2.1 + Spring Boot 4.1 + Embabel Agent 1.5.6, Maven. Built on the installed JDK 26, targeting Java 21 bytecode. Ollama for local models (`qwen3:8b`, `gemma4:e4b`, `embeddinggemma`), called through the `-8k` aliases. Postgres 17 + pgvector in Docker.

Base package: `com.orderassistant`.

## Commands

```bash
docker compose up -d                     # Postgres + pgvector on localhost:5434
./scripts/ollama-models.sh               # create/warm the 8k-context Ollama model aliases
./eval/run --eval.run=a,c                # voice/text eval harness (see eval/README.md)
./eval/run-presets                       # the eval on each shop type's sample shop (eval/presets, eval/catalogs)
./mvnw test                              # unit + integration tests (integration tests start Postgres via Testcontainers; Docker must be running)
./mvnw -q package -DskipTests            # build the jar
./scripts/run-app.sh                     # web app on :8081 (needs docker compose up); builds if stale, loads .env
./scripts/dev-chat-app.sh                # app for local chat testing (agent on, fake Graph API); then:
python3 scripts/dev-chat.py              # chat as a customer from the terminal (docs/MANUAL_TESTING.md)
# seller console: http://localhost:8081/console (Thymeleaf + htmx, our own CSS in static/console/assets)
python3 scripts/seed-insights-demo.py --email you@shop.test   # LOCAL only: 30 days of fake chats/orders for the shop pages (--clear removes them)
```

Spring Boot does not read `.env` itself: `scripts/run-app.sh` sources it, or export the variables. The app needs `WHATSAPP_APP_SECRET` and `WHATSAPP_VERIFY_TOKEN` to accept webhooks (it warns at startup if they're missing). `WHATSAPP_ECHO_ENABLED=true` turns on the Gate 2 echo reply; `AGENT_ENABLED=true` replies with the Embabel agent instead (Phase 3), and `DEV_SEED_CATALOG=eval/catalog.json` fills the dev shop with sample products. Voice notes (WhatsApp and the console test chat's record button) are listened to by `listening/VoiceNotes` with `LISTENER_MODEL`; `VOICE_ENABLED=false` turns that off. Customer photos (WhatsApp images and the test chat's camera button) are matched to products by `photos/CustomerPhotos` with `VISION_MODEL`; `VISION_ENABLED=false` turns that off. `SUMMARY_ENABLED=true` turns on the sellers' daily WhatsApp summary; keep it false until Meta approves the template (docs/META_SETUP.md section 5).

Code that needs the database must be `@Profile("!eval")`: the eval profile runs without a database.

Local ports: app 8081, Postgres 5434 (8080 and 5433 are used by another project on this machine).

## Conventions

- The product is called **ChatCounter** on everything users see (page titles, console header, docs). No "WhatsApp" in the name (Meta brand rules). The Kotlin package `com.orderassistant`, the database names and the GitHub repo name stay; renaming the repo needs the human's OK. Customers see the shop's name and bot name, never ChatCounter.
- Commit messages reference the plan task: `P2.3: webhook signature verification`.
- Kotlin data classes for domain and LLM output types; constructor injection; no field injection.
- Model names and thresholds come from config (`application.yml` / env vars), never hard-coded.
- Use the `-8k` Ollama aliases (`ollama/*.Modelfile`), not the base model names: Embabel doesn't send `num_ctx`, and without it gemma4 evicts qwen3.
- The LLM reports what the customer *said*; code maps it to catalog values (`CatalogResolver`). Don't ask the LLM to convert sizes or look up facts.
- Products have 0–3 named options (`product.option_names`, positional `variant.option_values`), not colour/size columns. The LLM returns the choices as said (`options`, `size`); code matches each against all of the product's options. Don't add code that assumes an option called Colour or Size.
- A product's selling mode (`shop/Selling.kt`: STOCK, ONE_OFF, MADE_TO_ORDER, PRE_ORDER, SERVICE) decides whether stock counts (`ShopProduct.canSell`); quantity prices go through `Pricing.lines`, deposits through `Quote.depositMinor`. Custom-detail answers are stored word for word and never sent to the LLM.
- Shop rules (`shop/ShopRules.kt`, `business.rules` JSON, edited on `/console/settings`): away mode, minimum order, cut-off, auto-confirm, hand-off words and amount, delivery/pickup, payment details, haggling ("last price?" read by `PriceHaggle` in code: fixed-price reply or hand-off; the LLM never discounts). Read them in `Router` / `ShopBrain` / `ReplyComposer`; give them to the LLM only as facts. Add new rules as fields with defaults.
- Shop-type presets (Phase C.6): `resources/presets/<ShopType>.json`, applied by `Presets.apply` at sign-up and from Settings. They only fill keys the shop hasn't set; never write a preset that overwrites. Sample shops per type are `eval/catalogs/<type>.json` (`DEV_SEED_CATALOG=eval/catalogs/food.json ./scripts/dev-chat-app.sh` on a fresh database).
- Customer messages (Phase C.5): each one a seller can reword is a `MessageKey` (`shop/Messages.kt`) whose default is the current wording; `ReplyComposer.say` fills it from code values. Sellers edit them and the `BotVoice` (name, tone, emoji, language, sign-off) on `/console/messages` (`business.messages` / `business.voice`). A new message with a price or total gets a required placeholder; tone and language steer only the LLM answer prompt.
- Product photos (Phase C.7): one per product in `product_photo` (512 px JPEG), uploaded on the catalog edit page. A customer photo is sent to the vision model only to pick a product code (`PhotoMatch.checked` keeps codes the shop has); the reply is written by `ReplyComposer` from the database, and the photo itself is not stored. Tap-to-order links are `shop/TapToOrder.kt`.
- Services are booked into free times from `shop/Bookings.kt` (`Slots` from opening hours, capacity and confirmed bookings; `TimeHints` reads "Saturday 10am" in code). The slot is checked again under the business row lock at confirmation. No calendar API.
- Delivery fees come from the shop's rules via `delivery/DeliveryResolver` (the shop's own areas, then by bus for a nationwide shop: bus-station fee on the order, bus fare paid on arrival); places come from the bundled Ghana list (`resources/geo/`, rebuilt with `scripts/build-gh-places.py`). No geocoding API at runtime.
- Agent: routing is decided in `agent/Router.kt` (pure code); actions in `ShopActions` stay thin and return result objects, never Unit. Customer-facing prices, totals and statuses are written in `ReplyComposer`, never by the LLM.
- Shop pages (Phase I: `insights/`, `inbox/`, `orders/`, `customers/`, `exports/`): reads are plain SQL behind `@PreAuthorize(... and @tenant.owns(#businessId))`, never showing test-chat customers; page wording is pure code (`*View`/`*Page` objects) so it can be unit-tested; anything sent to a customer is written by `ReplyComposer` and only inside the 24-hour window. Cross-shop queries only in the files `PlatformAccessTest` lists.
- Tests: unit-test Embabel actions with `FakeOperationContext` (see the skill's `references/testing.md`); integration tests use recorded webhook fixtures; agent flows extend `EmbabelMockitoIntegrationTest` (real planner, mocked LLM), see `AgentFlowIntegrationTest`.
