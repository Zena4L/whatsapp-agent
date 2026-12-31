# Self-serve SaaS: plan

Goal: a seller signs up, connects their WhatsApp number, fills in a short shop profile, and has a working order assistant. No code and no prompt writing.

Status: proposal (2026-12-31). Nothing here is in PLAN.md yet. It reshapes Phase 7 and pulls a few small pieces earlier.

## 1. Principle: sellers configure data, not the agent

The agent's skills stay fixed: take orders, answer questions about the shop, report status, hand off to a person. What a seller configures is the facts the agent works from:

| Seller sets | Used by (already exists) |
|---|---|
| Shop name, description, policies (returns, payment methods, hours) | `business.description` / `policies` → answer prompt (`ShopBrain.answer`) |
| Products: name, price, colours, sizes, stock, aliases, photo | `product` / `variant` → `ShopContext`, `CatalogResolver`, `Pricing` |
| Delivery areas and fees | `delivery_zone` → `Pricing`, `Router` |
| Currency | `business.currency` → `ReplyComposer` / `Money` |
| WhatsApp number | `business.whatsapp_phone_number_id` → webhook routing |

Sellers never write prompts or "instructions to the AI". This keeps the hard rules intact:
- Prices, stock and "paid" still come from the database.
- The agent stays on the shop (WhatsApp AI policy).
- A seller can't prompt-inject their own agent into a general chatbot.

Free text (description, policies) is given to the model as facts, and `PriceClaimGuardRail` still checks every answer.

## 2. What's already multi-tenant

- Every webhook is routed to a business by its `phone_number_id` (`BusinessRepository.findByPhoneNumberId`).
- Every table is scoped by `business_id`: customers, products, variants, orders, messages, conversation state, handoffs.
- Prompts and replies are built per business from the DB (`ShopRepository.load`, `ReplyComposer`).
- Catalog import already exists for one format (`Catalog.load` JSON → `ShopRepository.seedIfEmpty`).

So the engine needs little change. What's missing is **onboarding**: getting a number connected and the shop data in.

## 3. Gaps to close (small, mostly additive)

| # | Gap today | Change | Size |
|---|---|---|---|
| G1 | One global `WHATSAPP_ACCESS_TOKEN` | New `whatsapp_account` table (business_id, waba_id, phone_number_id, display number, **encrypted** token, status). `WhatsAppClient` looks up the token by `phone_number_id`; the global token stays as a dev fallback. | S |
| G2 | "a small shop in Ghana", "English, Twi and Pidgin" written into 3 prompts | `business.country`, `business.languages` columns, filled into the prompts. Defaults stay Ghana / English, Twi, Pidgin. | S |
| G3 | Global `AGENT_ENABLED` | `business.agent_enabled` (default off until the seller goes live). The global flag stays as a kill switch. | S |
| G4 | Catalog only from a JSON file at startup | Import service, reused by a form, a CSV upload and (later) the WhatsApp/Meta catalog. Same validation as `Catalog.load`. | M |
| G5 | No seller accounts | `seller_user` table plus Spring Security (email + magic link or password). One user owns one business at first. | M |
| G6 | No UI | Small web console (see §5). Server-rendered (Thymeleaf or htmx) to stay in the current stack. | M |
| G7 | Isolation not proven | P7.1 tests: no query crosses `business_id`; two shops side by side in `AgentFlowIntegrationTest`. | S |
| G8 | Hand-off goes nowhere | `business.handoff_phone`: notify the seller on WhatsApp when a customer asks for a person (template, P5.5). | S |

The webhook pipeline, signature check, queue, Embabel actions, Router, pricing, orders and guardrails stay as they are.

## 4. Connecting a WhatsApp number

| Path | Seller effort | What we need | When |
|---|---|---|---|
| **A. Embedded Signup** (target) | Click "Connect WhatsApp", log in with Facebook, pick or verify the number. **Coexistence** lets them keep using the WhatsApp Business app on the same number. | Our Meta app approved as a **Tech Provider**, business verification, `whatsapp_business_management` and `whatsapp_business_messaging` permissions. Signup returns WABA id + phone number id; we exchange the code for a token, store it encrypted (G1) and subscribe our app to their WABA's webhooks. One app secret, so `SignatureVerifier` is unchanged. | Before public launch (P7.2, P9.4) |
| **B. Assisted** (pilot) | None: we connect the number with them, on a call. | Their number added to *our* WABA through Meta Business Manager, or Path A done by us on their behalf. | Pilot (Phase 8) |
| **C. Bring your own Meta app** (dev only) | Create a Meta app, paste phone number id, token and app secret. | Per-business app secret and verify token. | Avoid: too hard for the target seller, and it doubles the secret handling. |

Recommendation: build G1 so Path A and Path B store the same `whatsapp_account` row. Use B for the pilot while the Tech Provider application runs. Starting that application is a human step.

## 5. Seller console (G6): five screens

1. **Sign up / log in.**
2. **Connect WhatsApp:** the Embedded Signup button (Path A), or a "we'll connect it with you" request (Path B). Shows the connected number and its status.
3. **Shop profile:** name, one-paragraph description, policies, currency, country and languages, hand-off phone. Each field has an example, e.g. "Returns within 3 days, unworn, with receipt."
4. **Products and delivery:** a table form with a CSV upload (template provided), plus delivery areas and fees. Later: "Import from my WhatsApp catalog" (Meta Commerce catalog → `product.wa_retailer_id`, which already exists).
5. **Test and go live:**
   - A chat box in the browser that runs the real agent with no WhatsApp involved. It's `dev-chat` in the browser: the same `AgentRunner`, with replies collected from the outbox and shown on the page.
   - A checklist: number connected, ≥ 1 product, ≥ 1 delivery area, test order done.
   - Then the **Go live** toggle (G3).

After go-live the console also shows orders, unpaid orders and hand-offs. That overlaps with Phase 6, which can use the same pages.

## 6. Scope: "a shop or whatever"

The engine fits **businesses that sell items, take orders and deliver**: fashion, cosmetics, food vendors, phone accessories, hair. Two settings stretch it a little without new flows:
- `product.track_stock = false`, for made-to-order items and food.
- Delivery optional (pickup only).

Bookings (salons, tutors) and quotes (printing, repairs) need different flows, such as time slots and custom pricing. They're a later product decision, not "without changing much".

## 7. Suggested order

Nothing here blocks Phase 5 (payments). Payments are per business anyway: each seller's provider keys are stored like the WhatsApp token.

1. **Now, cheap (before or with Phase 5):** G1, G2, G3, G7. They're small, remove hard-coded single-tenant spots and make later phases cheaper. No UI yet; shops are still created with SQL or the seed.
2. **Phase 7 reshaped as "Self-serve onboarding":** G4, G5, G6, G8, plus Path B for the pilot. The existing P7.3 (pause when the seller replies), P7.5 (knowledge base) and P7.6 (cost controls) stay.
3. **Before public launch (Phase 9):** Path A Embedded Signup with Coexistence, billing, per-seller limits.

## 8. Decisions for the human

- Accept "configure data, not prompts" as the product rule.
- Start the Meta **Tech Provider** application and business verification. They take weeks, and Embedded Signup depends on them.
- Who pays WhatsApp conversation fees: the seller, billed through us, or included in the price?
- Pilot connection path: B (assisted) recommended.
- Scope: product sellers only for v1, or bookings too?
- Data protection: the seller is the data controller for their customers and we're the processor. This needs a processor agreement and a privacy notice (P8.1), now for many sellers.

## 9. Risks

- **Meta approval time:** Tech Provider and business verification can take weeks, and the review may ask for a screencast of the onboarding flow.
- **Coexistence limits:** some features differ when the Business app and the API share a number. Check Meta's current docs before relying on it, as P7.3 already notes.
- **Per-business tokens are high-value secrets:** encrypt at rest, never log them, and rotate them if leaked (P9.6).
- **Local models at scale:** many shops share one Ollama box. Hosted models (P9.1) or a queue per business may be needed before many sellers join.
