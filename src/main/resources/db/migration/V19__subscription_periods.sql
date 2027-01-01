-- P9.5f: subscriptions as periods. A shop's plan is the period covering now; a paid period that hasn't started yet is
-- queued. Replaces V18's business.plan / plan_started_at / period_ends_at / extra_replies (copied over, then dropped).
-- Top-ups become confirmed TOPUP payments that carry their replies. Only platform work writes periods (BillingJobs).

CREATE TABLE subscription_period (
    id          UUID        PRIMARY KEY,
    business_id UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    plan        TEXT        NOT NULL CHECK (plan IN ('TRIAL', 'STARTER', 'BUSINESS', 'PRO')),
    starts_at   TIMESTAMPTZ NOT NULL,
    ends_at     TIMESTAMPTZ NOT NULL,
    -- The plan's AI replies when the period was created, so a later price change doesn't alter a paid period.
    replies     INTEGER     NOT NULL CHECK (replies >= 0),
    payment_id  UUID,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT subscription_period_order CHECK (ends_at > starts_at),
    CONSTRAINT subscription_period_payment_same_shop FOREIGN KEY (payment_id, business_id)
        REFERENCES billing_payment (id, business_id)
);
CREATE INDEX subscription_period_shop ON subscription_period (business_id, starts_at);

-- Every billing change, for the seller's history and for us: ids and plan codes only, never message text.
CREATE TABLE billing_event (
    id          UUID        PRIMARY KEY,
    business_id UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    kind        TEXT        NOT NULL,
    detail      TEXT,
    actor       TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX billing_event_shop ON billing_event (business_id, created_at);

-- One free trial per WhatsApp number: a keyed hash of the Meta phone number id, with the shop that first used it.
CREATE TABLE trial_number (
    number_hash TEXT        PRIMARY KEY,
    business_id UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Claims: what a confirmed payment did (START, RENEW, UPGRADE, DOWNGRADE, TOPUP) and a top-up's replies.
ALTER TABLE billing_payment
    ADD COLUMN applied_as TEXT,
    ADD COLUMN replies    INTEGER CHECK (replies IS NULL OR replies >= 0);
-- One MoMo transaction id can back one live claim, across all shops.
CREATE UNIQUE INDEX billing_payment_momo_ref_once ON billing_payment (lower(momo_ref)) WHERE status IN ('PENDING', 'CONFIRMED');

-- The plan the seller means to pay for next (chosen at sign-up or on the Plan page); NONE = don't renew.
ALTER TABLE business ADD COLUMN next_plan TEXT CHECK (next_plan IN ('STARTER', 'BUSINESS', 'PRO', 'NONE'));

-- Copy V18's plan columns into periods (replies as configured when V18 shipped).
INSERT INTO subscription_period (id, business_id, plan, starts_at, ends_at, replies)
SELECT gen_random_uuid(), id, plan, plan_started_at, period_ends_at,
       CASE plan WHEN 'TRIAL' THEN 100 WHEN 'STARTER' THEN 600 WHEN 'BUSINESS' THEN 2000 ELSE 6000 END
FROM business WHERE plan <> 'NONE' AND period_ends_at > plan_started_at;
INSERT INTO billing_payment (id, business_id, kind, amount_minor, momo_ref, status, created_at, confirmed_at, confirmed_by, applied_as, replies)
SELECT gen_random_uuid(), id, 'TOPUP', 5000, 'V19-MIGRATED-' || left(id::text, 8), 'CONFIRMED', plan_started_at, plan_started_at, 'migration', 'TOPUP', extra_replies
FROM business WHERE extra_replies > 0 AND plan <> 'NONE';

ALTER TABLE business DROP COLUMN plan, DROP COLUMN plan_started_at, DROP COLUMN period_ends_at, DROP COLUMN extra_replies;

-- Row-level security like every shop table (V5).
DO $$
DECLARE t text;
BEGIN
    FOR t IN SELECT unnest(ARRAY['subscription_period', 'billing_event', 'trial_number'])
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I TO oa_app USING (business_id = app_tenant()) WITH CHECK (business_id = app_tenant())', t);
        EXECUTE format('CREATE POLICY platform_access ON %I TO oa_platform USING (true) WITH CHECK (true)', t);
    END LOOP;
END $$;

-- A shop reads its periods and history; only platform work changes periods or trial numbers, and history is append-only.
REVOKE INSERT, UPDATE, DELETE ON subscription_period FROM oa_app;
REVOKE INSERT, UPDATE, DELETE ON trial_number FROM oa_app;
REVOKE UPDATE, DELETE ON billing_event FROM oa_app;
