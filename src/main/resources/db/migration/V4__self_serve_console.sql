-- Phase S: self-serve seller console (docs/SAAS_PLAN.md G1-G5).

-- Shop settings a seller fills in. Country and languages go into the prompts (G2).
ALTER TABLE business
    ADD COLUMN country                 TEXT        NOT NULL DEFAULT 'Ghana',
    ADD COLUMN languages               TEXT[]      NOT NULL DEFAULT '{English,Twi,Ghanaian Pidgin}',
    ADD COLUMN agent_enabled           BOOLEAN     NOT NULL DEFAULT FALSE,  -- the seller's "go live" switch (G3)
    ADD COLUMN handoff_phone           TEXT,                                -- where "talk to a person" alerts go (G8)
    ADD COLUMN connect_requested_at    TIMESTAMPTZ,                         -- "we connect it with you" request
    ADD COLUMN test_order_confirmed_at TIMESTAMPTZ;                         -- first confirmed order in the console test chat

-- Businesses that existed before the console were dev shops already answering through the agent.
UPDATE business SET agent_enabled = TRUE;

-- One connected WhatsApp number per business, with its own access token (G1).
-- business.whatsapp_phone_number_id stays the routing key for webhooks and is kept in step with this row.
CREATE TABLE whatsapp_account (
    business_id      UUID PRIMARY KEY REFERENCES business (id),
    phone_number_id  TEXT        NOT NULL UNIQUE,
    waba_id          TEXT,
    display_phone    TEXT,
    access_token_enc TEXT,                       -- AES-GCM, key from APP_ENCRYPTION_KEY; null = use the global dev token
    connected_via    TEXT        NOT NULL CHECK (connected_via IN ('MANUAL', 'EMBEDDED_SIGNUP')),
    connected_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Seller logins (G5). One owner per business for now.
CREATE TABLE seller_user (
    id            UUID PRIMARY KEY,
    business_id   UUID        NOT NULL REFERENCES business (id),
    email         TEXT        NOT NULL,
    display_name  TEXT        NOT NULL,
    password_hash TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX seller_user_email ON seller_user (lower(email));

-- Customers created by the console test chat: kept apart from real customers.
ALTER TABLE customer ADD COLUMN is_test BOOLEAN NOT NULL DEFAULT FALSE;
