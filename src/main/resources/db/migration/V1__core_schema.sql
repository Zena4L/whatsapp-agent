-- P2.1 core schema. Every tenant-owned table carries business_id (P7.1 tenant isolation).
-- Money is stored in minor units (pesewas for GHS). Prices come from here, never from the LLM.

CREATE TABLE business (
    id                       UUID PRIMARY KEY,
    name                     TEXT        NOT NULL,
    whatsapp_phone_number_id TEXT UNIQUE,            -- Cloud API phone number id that receives messages
    currency                 TEXT        NOT NULL DEFAULT 'GHS',
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE customer (
    id           UUID PRIMARY KEY,
    business_id  UUID        NOT NULL REFERENCES business (id),
    wa_user_id   TEXT        NOT NULL,               -- WhatsApp user id as seen by this business (see Decision Log)
    phone        TEXT,                               -- optional: may be absent for username-only users
    display_name TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (business_id, wa_user_id)
);

CREATE TABLE product (
    id          UUID PRIMARY KEY,
    business_id UUID        NOT NULL REFERENCES business (id),
    code        TEXT        NOT NULL,                -- short code, e.g. SNK-AIR (tap-to-order links, P7.4)
    name        TEXT        NOT NULL,
    aliases     TEXT[]      NOT NULL DEFAULT '{}',
    price_minor BIGINT      NOT NULL CHECK (price_minor >= 0),
    active      BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (business_id, code)
);

CREATE TABLE variant (
    id          UUID PRIMARY KEY,
    business_id UUID    NOT NULL REFERENCES business (id),
    product_id  UUID    NOT NULL REFERENCES product (id),
    colour      TEXT,
    size        TEXT,
    stock       INTEGER NOT NULL DEFAULT 0 CHECK (stock >= 0),
    reserved    INTEGER NOT NULL DEFAULT 0 CHECK (reserved >= 0 AND reserved <= stock),
    UNIQUE NULLS NOT DISTINCT (product_id, colour, size)
);

CREATE TABLE customer_order (
    id                 UUID PRIMARY KEY,
    business_id        UUID        NOT NULL REFERENCES business (id),
    customer_id        UUID        NOT NULL REFERENCES customer (id),
    status             TEXT        NOT NULL CHECK (status IN
                         ('PENDING_CONFIRMATION', 'CONFIRMED', 'PAID', 'PART_PAID',
                          'OUT_FOR_DELIVERY', 'DELIVERED', 'CANCELLED')),
    delivery_location  TEXT,
    delivery_time_text TEXT,
    total_minor        BIGINT      NOT NULL DEFAULT 0 CHECK (total_minor >= 0),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX customer_order_business_status ON customer_order (business_id, status);

CREATE TABLE order_item (
    id               UUID PRIMARY KEY,
    business_id      UUID    NOT NULL REFERENCES business (id),
    order_id         UUID    NOT NULL REFERENCES customer_order (id),
    variant_id       UUID    NOT NULL REFERENCES variant (id),
    qty              INTEGER NOT NULL CHECK (qty > 0),
    unit_price_minor BIGINT  NOT NULL CHECK (unit_price_minor >= 0)  -- copied from product at proposal time
);

CREATE TABLE payment (
    id           UUID PRIMARY KEY,
    business_id  UUID        NOT NULL REFERENCES business (id),
    order_id     UUID        NOT NULL REFERENCES customer_order (id),
    provider     TEXT        NOT NULL,
    provider_ref TEXT        NOT NULL,
    amount_minor BIGINT      NOT NULL CHECK (amount_minor >= 0),
    status       TEXT        NOT NULL,
    raw          JSONB,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (provider, provider_ref)                  -- payment webhooks are idempotent on the provider reference
);

-- Raw webhook deliveries, stored before replying 200 and processed asynchronously (P2.2 inbox/outbox).
CREATE TABLE webhook_event (
    id           UUID PRIMARY KEY,
    source       TEXT        NOT NULL,               -- 'whatsapp' (payment providers later)
    payload      JSONB       NOT NULL,
    status       TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    attempts     INTEGER     NOT NULL DEFAULT 0,
    last_error   TEXT,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at TIMESTAMPTZ
);
CREATE INDEX webhook_event_pending ON webhook_event (received_at) WHERE status = 'PENDING';

CREATE TABLE message_log (
    id                    UUID PRIMARY KEY,
    business_id           UUID        NOT NULL REFERENCES business (id),
    customer_id           UUID REFERENCES customer (id),
    direction             TEXT        NOT NULL CHECK (direction IN ('IN', 'OUT')),
    wa_message_id         TEXT,                      -- wamid.*; null for outbound until the API returns it
    modality              TEXT        NOT NULL,
    text                  TEXT,
    reply_to_wa_message_id TEXT,                     -- context.id: the message being replied to
    payload               JSONB,
    handled_at            TIMESTAMPTZ,               -- set once the inbound handler finished (at-least-once handling)
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- P2.4 idempotency: Meta retries webhooks, so an inbound message id is stored once.
CREATE UNIQUE INDEX message_log_inbound_wamid ON message_log (wa_message_id) WHERE direction = 'IN';
CREATE INDEX message_log_conversation ON message_log (business_id, customer_id, created_at);

CREATE TABLE audio_asset (
    id             UUID PRIMARY KEY,
    business_id    UUID        NOT NULL REFERENCES business (id),
    message_log_id UUID        NOT NULL REFERENCES message_log (id),
    media_id       TEXT        NOT NULL,             -- WhatsApp media id
    mime_type      TEXT,
    sha256         TEXT,
    storage_path   TEXT,
    size_bytes     BIGINT,
    transcript     TEXT,
    confidence     DOUBLE PRECISION,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
