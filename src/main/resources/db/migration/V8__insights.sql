-- Phase I: shop insights and actions (PLAN.md, Phase I).

-- What each bot turn meant. Written by TurnRecorder after the route action; never read by the agent.
CREATE TABLE conversation_turn (
    id             UUID PRIMARY KEY,
    business_id    UUID        NOT NULL REFERENCES business (id),
    customer_id    UUID        NOT NULL REFERENCES customer (id),
    message_log_id UUID REFERENCES message_log (id),
    modality       TEXT        NOT NULL,
    intent         TEXT,                             -- IntentType; null for button taps
    route          TEXT        NOT NULL,             -- Route
    confidence     DOUBLE PRECISION,
    products       JSONB       NOT NULL DEFAULT '[]', -- [{code, mention, colour, size, qty}]
    missing_kind   TEXT,                             -- why the bot asked again: STOCK, NOT_SERVED, PRODUCT, ...
    missing_detail TEXT,                             -- e.g. "AIRMAX|black|42" or the place asked for
    order_id       UUID REFERENCES customer_order (id),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX conversation_turn_time ON conversation_turn (business_id, created_at);
CREATE INDEX conversation_turn_customer ON conversation_turn (business_id, customer_id, created_at);
CREATE UNIQUE INDEX conversation_turn_message ON conversation_turn (message_log_id) WHERE message_log_id IS NOT NULL;

-- Every status change of an order, so a confirmed order that was later cancelled still counts as confirmed.
CREATE TABLE order_event (
    id             UUID PRIMARY KEY,
    business_id    UUID        NOT NULL REFERENCES business (id),
    order_id       UUID        NOT NULL REFERENCES customer_order (id),
    from_status    TEXT,
    to_status      TEXT        NOT NULL,
    actor          TEXT        NOT NULL CHECK (actor IN ('AGENT', 'CUSTOMER', 'SELLER', 'SYSTEM')),
    reason         TEXT,
    seller_user_id UUID REFERENCES seller_user (id),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX order_event_time ON order_event (business_id, created_at);
CREATE INDEX order_event_order ON order_event (order_id, created_at);

-- Orders placed before V8: the proposal at created_at, and the current status at updated_at if it moved on.
INSERT INTO order_event (id, business_id, order_id, from_status, to_status, actor, reason, created_at)
SELECT gen_random_uuid(), business_id, id, NULL, 'PENDING_CONFIRMATION', 'AGENT', 'backfill', created_at
FROM customer_order;
INSERT INTO order_event (id, business_id, order_id, from_status, to_status, actor, reason, created_at)
SELECT gen_random_uuid(), business_id, id, 'PENDING_CONFIRMATION', status, 'SYSTEM', 'backfill', updated_at
FROM customer_order WHERE status <> 'PENDING_CONFIRMATION';

-- Who wrote an outbound message.
ALTER TABLE message_log
    ADD COLUMN sent_by        TEXT CHECK (sent_by IN ('AGENT', 'SELLER', 'SYSTEM')),
    ADD COLUMN seller_user_id UUID REFERENCES seller_user (id);
UPDATE message_log SET sent_by = 'AGENT' WHERE direction = 'OUT';
CREATE INDEX message_log_time ON message_log (business_id, sent_at);

-- The seller took over this chat until then; tags the seller chose.
ALTER TABLE customer
    ADD COLUMN bot_paused_until TIMESTAMPTZ,
    ADD COLUMN tags             TEXT[] NOT NULL DEFAULT '{}';

CREATE TABLE customer_note (
    id             UUID PRIMARY KEY,
    business_id    UUID        NOT NULL REFERENCES business (id),
    customer_id    UUID        NOT NULL REFERENCES customer (id),
    seller_user_id UUID REFERENCES seller_user (id),
    text           TEXT        NOT NULL CHECK (length(text) BETWEEN 1 AND 2000),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX customer_note_customer ON customer_note (business_id, customer_id, created_at);

-- Daily summary settings and the shop's time zone (day boundaries in insights).
ALTER TABLE business
    ADD COLUMN time_zone       TEXT    NOT NULL DEFAULT 'Africa/Accra',
    ADD COLUMN summary_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN summary_hour    INTEGER NOT NULL DEFAULT 20 CHECK (summary_hour BETWEEN 0 AND 23),
    ADD COLUMN summary_sent_on DATE;

CREATE INDEX customer_order_status ON customer_order (business_id, status, created_at);

-- Tenant isolation for the new tables (same policies as V5).
DO $$
DECLARE t text;
BEGIN
    FOR t IN SELECT unnest(ARRAY['conversation_turn', 'order_event', 'customer_note'])
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I TO oa_app USING (business_id = app_tenant()) WITH CHECK (business_id = app_tenant())', t);
        EXECUTE format('CREATE POLICY platform_access ON %I TO oa_platform USING (true) WITH CHECK (true)', t);
    END LOOP;
END $$;
