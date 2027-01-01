-- P9.5a: plans, AI-reply metering and manual MoMo payments (billing/ package).
--
-- business.plan is the shop's plan; plan_started_at..period_ends_at is the current period, whose REPLY usage events
-- count against the plan's allowance; extra_replies are unused top-up replies, kept while a plan is active.
-- Existing shops (and any shop created without a plan) start a 14-day trial from now.
ALTER TABLE business
    ADD COLUMN plan            TEXT        NOT NULL DEFAULT 'TRIAL'
        CHECK (plan IN ('TRIAL', 'STARTER', 'BUSINESS', 'PRO', 'NONE')),
    ADD COLUMN plan_started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN period_ends_at  TIMESTAMPTZ NOT NULL DEFAULT now() + INTERVAL '14 days',
    ADD COLUMN extra_replies   INTEGER     NOT NULL DEFAULT 0 CHECK (extra_replies >= 0);

-- One row per kind per answered customer message. REPLY counts against the allowance; VOICE and PHOTO are kept for
-- insights. Unique per (message, kind), so a retried turn is never billed twice. Deleting a message keeps the count.
CREATE TABLE usage_event (
    id             UUID        PRIMARY KEY,
    business_id    UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    message_log_id UUID,
    kind           TEXT        NOT NULL CHECK (kind IN ('REPLY', 'VOICE', 'PHOTO')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT usage_event_once UNIQUE (message_log_id, kind),
    CONSTRAINT usage_event_message_same_shop FOREIGN KEY (message_log_id, business_id)
        REFERENCES message_log (id, business_id) ON DELETE SET NULL (message_log_id)
);
CREATE INDEX usage_event_period ON usage_event (business_id, kind, created_at);

-- A seller's "I've paid" claim for a plan or a top-up, confirmed or rejected by an operator (platform work only).
CREATE TABLE billing_payment (
    id           UUID        PRIMARY KEY,
    business_id  UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    kind         TEXT        NOT NULL CHECK (kind IN ('PLAN', 'TOPUP')),
    plan         TEXT        CHECK (plan IN ('STARTER', 'BUSINESS', 'PRO')),
    amount_minor BIGINT      NOT NULL CHECK (amount_minor > 0),
    momo_ref     TEXT        NOT NULL,
    status       TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmed_at TIMESTAMPTZ,
    confirmed_by TEXT,
    CONSTRAINT billing_payment_plan_kind CHECK ((kind = 'PLAN') = (plan IS NOT NULL)),
    CONSTRAINT billing_payment_id_business UNIQUE (id, business_id)
);
CREATE INDEX billing_payment_pending ON billing_payment (created_at) WHERE status = 'PENDING';
CREATE INDEX billing_payment_shop ON billing_payment (business_id, created_at);

-- Row-level security like every shop table (V5).
DO $$
DECLARE t text;
BEGIN
    FOR t IN SELECT unnest(ARRAY['usage_event', 'billing_payment'])
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I TO oa_app USING (business_id = app_tenant()) WITH CHECK (business_id = app_tenant())', t);
        EXECUTE format('CREATE POLICY platform_access ON %I TO oa_platform USING (true) WITH CHECK (true)', t);
    END LOOP;
END $$;

-- A seller may add a claim and read theirs, never confirm one: status changes are platform work (BillingJobs).
REVOKE UPDATE, DELETE ON billing_payment FROM oa_app;
