# Security and tenant isolation plan (Phase SEC)

Status: **decision 1 taken (Postgres RLS, 2026-12-31)**; decisions 2–4 open (end of this file). Written 2026-12-31 after Phase S.

Goal: every person and every agent sees and changes only what it should. A seller sees only their own shop. An agent
turn sees only the shop and the customer it is answering. A bug in one query must not be enough to leak another
shop's data.

---

## 1. Where we are

**Update 2027-01-01 (SEC.1, SEC.2 and the SEC.8 audit fixes done):** RLS is the backstop (gaps 1 and 3 below are
closed), foreign keys carry `business_id` (V17), the app can log in as `oa_runtime` which owns nothing
(`scripts/db-app-role.sh`; gap 2 is closed once that runs), login throttling and cookie/header settings are in (part
of gap 4), and LLM turns are rate-limited (gap 5). Raw payloads are cleared after 30 days and a seller can erase a
customer. Still open: audit trail (gap 6), key rotation (gap 7), roles and operator login, and SEC.5 (email, MFA).
The table and list below describe the starting point before Phase SEC.

What Phase S already gives us:

| Area | Today |
|---|---|
| Seller login | Spring Security form login, BCrypt (delegating encoder), CSRF on, session id changed on sign-in, strict CSP, frames denied, everything not listed is denied. |
| Webhooks | Public, but every POST must carry a valid `X-Hub-Signature-256`; idempotent per wamid. |
| Tenant scoping | By convention only: every repository method takes a `businessId` and puts it in the `WHERE`. Console controllers take it from the signed-in seller, never from the request. One MockMvc test proves two shops can't touch each other's products. |
| Agent | Each turn gets a fresh Embabel process with only that business's shop and that customer's conversation. The LLM has no tools; prices, stock and "paid" are written by code. |
| Secrets | Sellers' WhatsApp tokens are AES-GCM encrypted with `APP_ENCRYPTION_KEY`. |

The gaps:

1. **Isolation depends on every developer remembering `AND business_id = :b`.** One missed condition leaks data. Nothing in the database stops it.
2. **The app connects to Postgres as the owner of every table**, with full rights, including `DROP`.
3. **Agents run with no identity.** The webhook worker and the agent run with an empty `SecurityContext`, so nothing can check what an agent turn may do. "The LLM never marks an order paid" is held by code structure only.
4. **No login throttling, account recovery, email verification, MFA, roles or support (operator) access.**
5. **No rate limits** on LLM turns: one noisy customer or seller can use up the whole Ollama box.
6. **No audit trail** of who changed prices, stock, tokens or the live switch.
7. **One encryption key, no rotation.**

## 2. Hibernate multi-tenancy: what it offers and why it isn't the main answer here

**We don't use Hibernate today.** All data access is plain SQL through `JdbcClient` (9 classes), on purpose:
`FOR UPDATE` row locks for stock, `ON CONFLICT` upserts, Postgres arrays, and queue claims with leases. Using
Hibernate's multi-tenancy would mean moving these repositories to JPA first.

What Hibernate offers (Hibernate 6+/7, the version Spring Boot 4 ships):

| Strategy | How | Fit for us |
|---|---|---|
| **Discriminator** (`@TenantId` on a `businessId` field + a `CurrentTenantIdentifierResolver` bean) | Hibernate adds `business_id = ?` to entity queries and fills the column on insert. | It's the closest fit, but it only covers what Hibernate generates. Native SQL is not filtered: you add the tenant condition yourself. There have also been bugs where loading by primary key, `byId` / `byMultipleIds`, and updates and deletes skipped the filter (HHH-16830, HHH-16561, HHH-16889). Our hottest paths (stock reservation, queue claims) would stay native SQL, which is exactly where it doesn't help. |
| **Schema per tenant** (`MultiTenantConnectionProvider` switches `search_path`) | One schema per shop. | Strong isolation, but we expect thousands of small shops: thousands of schemas, a Flyway run per schema, and pooling headaches. Not worth it. |
| **Database per tenant** | One database per shop. | Same problem, worse. Only for a big customer that demands it. |

**Recommendation: enforce isolation in Postgres itself with Row-Level Security (RLS).** It applies to every query
path: `JdbcClient` today, Hibernate later if we adopt it, and hand-written SQL in a hurry. If we move to JPA one
day, `@TenantId` becomes a second layer fed by the same tenant context, not the only one.

## 3. The design: three layers

```
 who is acting ──► TenantContext ──► Spring Security checks ──► Postgres RLS
 seller (login)        businessId       @PreAuthorize on          policy: business_id =
 agent turn            + principal      services, per action       current_setting('app.tenant_id')
 payment webhook                        authority
 operator (us)
```

### 3.1 One tenant context, always set by code

Every piece of work runs as a principal with one business id:

| Principal | Created by | Business id comes from | May do |
|---|---|---|---|
| `SellerPrincipal` (exists) | Form login | `seller_user.business_id` | Console actions for their shop |
| `AgentPrincipal` (new) | `WebhookProcessor` after routing by `phone_number_id`; the test chat | The routed business; the seller's business for the test chat | Read catalog, propose orders, confirm a pending order **only from a customer's button tap or "yes"**, hand off. Never edit the catalog, never mark paid. |
| `PaymentWebhookPrincipal` (Phase 5) | The payment provider's signed webhook | The order's business | Mark paid, the only principal allowed to |
| `OperatorPrincipal` (new) | Separate operator login with MFA | None by default; picks a shop to "act as", which is logged | Support: connect numbers for "we connect it with you", read-only by default |
| Platform (no principal) | Startup, queue polling | None | Only the few cross-tenant jobs listed in 3.3 |

`WebhookProcessor` puts the `AgentPrincipal` into the `SecurityContext` around `handler.handle(...)` and clears it in
`finally`. Check whether Embabel runs actions on other threads (see gaps.md). If it does, wrap its executor with
`DelegatingSecurityContextExecutor` so the context follows.

### 3.2 Spring Security checks (method security)

- `@EnableMethodSecurity`. Every service entry point that reads or writes shop data checks the caller:
  `@PreAuthorize("@tenant.owns(#businessId)")`, where `tenant.owns` compares against the current principal's business.
- **Per-action authorities**, so the hard rules become checked permissions instead of conventions:
  - `ORDER_PROPOSE`, `ORDER_CONFIRM` → agent, seller
  - `ORDER_MARK_PAID` → payment webhook only
  - `CATALOG_EDIT`, `SHOP_GO_LIVE`, `WHATSAPP_CONNECT` → seller (owner), operator
  - `TOKEN_READ` → the WhatsApp client's sending path only, never a page
- A mismatch is a 404 for sellers (don't reveal that a row exists) and an alert in the logs.

### 3.3 Postgres Row-Level Security (the backstop)

- New migration:
  - Create two login roles: `oa_app` (normal work, **subject to RLS**) and `oa_platform` (`BYPASSRLS`, used by a short, named list of classes). Flyway keeps the owner role and the app stops using it.
  - Enable **and force** RLS (`ENABLE` + `FORCE ROW LEVEL SECURITY`) on every table with `business_id`, with the policy `business_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid`. If no tenant is set, the query sees nothing. It fails closed instead of seeing everything.
  - `business` gets `id = ...` as its policy.
- **Setting the tenant safely with a connection pool:** subclass `DataSourceTransactionManager` and override
  `prepareTransactionalConnection` to run `SELECT set_config('app.tenant_id', ?, true)` with the current principal's
  business. The `true` makes it transaction-local, so it is gone at commit or rollback. A plain `SET` would stay on the
  pooled connection and leak one shop's tenant into the next request. Work outside a transaction sees no rows, so a
  forgotten `@Transactional` fails in tests instead of leaking.
- **What legitimately crosses tenants** goes through `oa_platform`, in classes in one package, checked by an
  architecture test:
  - claiming webhook events from the queue
  - routing by `phone_number_id`
  - looking up a seller by email at login
  - sign-up (creates the business)
  - the operator's shop list
- Keep the `AND business_id = :b` already in our SQL. It stays as the first layer and keeps query plans good.

### 3.4 Protecting the agents

1. **Identity and least privilege**: `AgentPrincipal` with the authorities above. An agent turn physically can't change prices or mark orders paid, even if a future LLM tool tries.
2. **Future LLM tools**: a tool gets the business id from the context, never as an argument the LLM fills in. Tools with side effects need an authority. Tool results are scoped by RLS.
3. **Prompt injection**: a customer's text can't change the tenant, permissions or prices, because those are code and database. Seller-written profile text goes into prompts, so cap its length and strip control characters. A seller can only influence their own agent, and the output guardrails (shop-only, no invented amounts) still apply.
4. **Cost and abuse limits** (Bucket4j, in memory for one instance, Postgres-backed later):
   - LLM turns per customer per minute, and per business per hour; over the limit, a short "give me a moment" reply with no LLM call.
   - Test-chat turns per seller.
   - Cap on webhook body size and voice-note length.
5. **Audit log** (`audit_event` table, append-only for `oa_app`): actor (seller, agent, operator, payment), business, action, target, before/after for prices and stock, IP for console actions. Agent order actions are logged with the inbound wamid.

### 3.5 Seller and operator authentication

| Item | How (Spring Security 7) | When |
|---|---|---|
| Login throttling and lockout | Count failures per email and per IP from authentication failure events; slow down, then lock for 15 minutes. | SEC.4 |
| Session hardening | Cookies `Secure` (prod), `HttpOnly`, `SameSite=Lax`; 30-minute idle timeout; HSTS in prod; `spring-session-jdbc` once we run more than one instance; on password change, sign out other sessions. | SEC.4 |
| Actuator | Only `/actuator/health` public; the rest needs `OPERATOR`. | SEC.4 |
| Roles | `OWNER` now, `STAFF` later (orders but no tokens or prices), `OPERATOR` for us. | SEC.4 |
| Operator role (P9.5a) | `OPERATOR` is granted at login to seller emails listed in `APP_OPERATOR_EMAILS` (`SellerUserRepository`), never by a request. `/operator/**` needs it (`SecurityConfig`), and `BillingJobs` checks it again with `@PreAuthorize`. Operators only list, confirm and reject payment claims; that work runs on `oa_platform` in `billing/BillingJobs.kt` (in the `PlatformAccessTest` list) and logs ids only. Sellers add claims and read their own; `oa_app` has no UPDATE or DELETE on `billing_payment`. MFA for operators stays a SEC.5 item. | P9.5a |
| Billing periods and dev switches (P9.5f) | Shop work (`oa_app`) can read its periods, history and trial record but not write them: `subscription_period` and `trial_number` have no INSERT/UPDATE/DELETE for `oa_app`, `billing_event` no UPDATE/DELETE; periods change only in `BillingJobs` (platform role) and at sign-up / connect. `trial_number` stores an HMAC of the phone number id, keyed with the console encryption key. `BILLING_FAKE_CHECKOUT`, `BILLING_TEST_TOOLS` and `BILLING_CLOCK_OFFSET` make the app refuse to start under the `cloud` profile (a fake payment there would be a free plan). MoMo transaction ids are unique (case-insensitive) across shops. | P9.5f |
| Email verification and password reset | Spring Security one-time-token login (`oneTimeTokenLogin`) sends a link. **Needs an email provider (human decision).** | SEC.5 |
| MFA | `@EnableMultiFactorAuthentication`. Required for operators. For sellers, required for connecting a number or changing the token (step-up), otherwise optional. | SEC.5 |
| Passkeys | `spring-security-webauthn`, offered as a password-free sign-in. | SEC.5 |
| Breached-password check | Spring's `CompromisedPasswordChecker` (Have I Been Pwned; only a 5-character hash prefix leaves the server). **Calls an outside service: human decision.** | SEC.5 |

### 3.6 Secrets

- Ciphertext gets a key id prefix (`k1:...`). `APP_ENCRYPTION_KEYS` holds several keys, and a re-encrypt job moves tokens to the newest one.
- Separate database passwords for `oa_app` and `oa_platform`, in `.env` / the host's secret store, added to `.env.example`.

## 4. Tasks

- **SEC.1** Tenant context and principals: `AgentPrincipal` set around each agent turn (webhook and test chat), `TenantContext` helper, `@EnableMethodSecurity`, `tenant.owns(...)`, per-action authorities on `OrderService`, `ShopAdminRepository` and the WhatsApp connect/token paths.
- **SEC.2** RLS:
  - Migration for the roles, the policies and `FORCE`.
  - One pool running as `oa_app`; platform work switches to `oa_platform` with `SET LOCAL ROLE` for one transaction (chosen over two data sources: see the PLAN.md Decision Log).
  - Transaction manager hook that sets `app.tenant_id` per transaction.
  - Fix any reads that ran outside a transaction.
  - The roles are created by migration V5 (NOLOGIN); in production, grant both to the app's login role.
- **SEC.3** Agent protection: rate limits (customer, business, test chat), prompt-text limits on seller fields, the `audit_event` table and its writers.
- **SEC.4** Login hardening: throttling and lockout, session and cookie settings, roles, operator login, actuator lockdown.
- **SEC.5** Account recovery and stronger sign-in: email verification, password reset, MFA (operators required, sellers step-up), passkeys. Blocked on the email provider decision.
- **SEC.6** Key rotation for stored tokens.
- **SEC.7** Tests:
  - A tenant isolation suite: two shops, every repository; as A, B's rows are invisible; with no tenant, nothing is visible.
  - An architecture test (only `platform` classes use the platform data source).
  - An agent can't call `markPaid` or catalog edits.
  - Every console endpoint checked for anonymous access, another tenant and missing CSRF.
- 🚦 **Gate SEC**: the human reviews the isolation tests and tries to read another shop's data through the console, URL ids and the test chat, and can't.

Order: SEC.1 → SEC.2 → SEC.7 (isolation part) → SEC.3 → SEC.4 → SEC.5 → SEC.6. SEC.1–SEC.3 don't need
anything from the human beyond decision 1.

## 5. Decisions for the human

1. **Isolation mechanism**: Postgres RLS on our current `JdbcClient` code *(recommended)*, or move the repositories to JPA/Hibernate and use `@TenantId` (bigger rewrite; native SQL for stock and the queue stays outside its filter).
2. **Email provider** for verification and password reset (needed for SEC.5).
3. **Breached-password check** against Have I Been Pwned: yes or no.
4. **MFA for sellers**: optional with step-up for sensitive actions *(recommended)*, or required for everyone.

## Sources

- Hibernate `@TenantId` gaps: [loading by primary key](https://discourse.hibernate.org/t/tenantid-filtering-when-loading-by-primary-key/9250), [EntityManager.find](https://discourse.hibernate.org/t/multi-tenancy-and-entitymanager-find-method/7752), [update query issue](https://discourse.hibernate.org/t/update-query-with-multitenancy-generating-invalid-sql/11292), [HSEARCH-5031](https://hibernate.atlassian.net/browse/HSEARCH-5031)
- Spring Security 7: [MFA reference](https://docs.spring.io/spring-security/reference/7.0/servlet/authentication/mfa.html), [passkeys reference](https://docs.spring.io/spring-security/reference/7.0/servlet/authentication/passkeys.html), [Baeldung on MFA](https://www.baeldung.com/spring-security-7-mfa)
- RLS: [AWS: multi-tenant isolation with RLS](https://aws.amazon.com/blogs/database/multi-tenant-data-isolation-with-postgresql-row-level-security), [AWS prescriptive guidance](https://docs.aws.amazon.com/prescriptive-guidance/latest/saas-multitenant-managed-postgresql/rls.html), [two traps that disable RLS](https://dev.to/wenceslaudev/postgres-rls-multi-tenancy-two-traps-that-silently-disable-your-policies-5gn8), [why tenant context must be per transaction](https://dev.to/m_zinger_2fc60eb3f3897908/why-tenant-context-must-be-scoped-per-transaction-3aop)
