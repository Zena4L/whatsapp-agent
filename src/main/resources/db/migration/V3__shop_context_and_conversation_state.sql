-- Phase 3: business context, delivery zones, conversation state, order proposals.

-- P3.3 business profile and policies (shown to the customer as facts, never invented by the LLM).
ALTER TABLE business
    ADD COLUMN description TEXT,
    ADD COLUMN policies    TEXT;                     -- free text: returns, payment methods, opening hours

CREATE TABLE delivery_zone (
    id          UUID PRIMARY KEY,
    business_id UUID    NOT NULL REFERENCES business (id),
    name        TEXT    NOT NULL,
    aliases     TEXT[]  NOT NULL DEFAULT '{}',
    fee_minor   BIGINT  NOT NULL CHECK (fee_minor >= 0),
    active      BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (business_id, name)
);

-- P3.5: catalog item id from WhatsApp product messages (referred_product.product_retailer_id).
ALTER TABLE product
    ADD COLUMN description    TEXT,
    ADD COLUMN wa_retailer_id TEXT;
CREATE UNIQUE INDEX product_wa_retailer ON product (business_id, wa_retailer_id) WHERE wa_retailer_id IS NOT NULL;

-- Conversation history order: when the customer sent it, not when we processed it (review finding).
-- P3.5: which product or order an outbound message was about, so "this one" replies can be resolved.
ALTER TABLE message_log
    ADD COLUMN sent_at    TIMESTAMPTZ,
    ADD COLUMN product_id UUID REFERENCES product (id),
    ADD COLUMN order_id   UUID REFERENCES customer_order (id);
UPDATE message_log SET sent_at = created_at WHERE sent_at IS NULL;
ALTER TABLE message_log ALTER COLUMN sent_at SET NOT NULL, ALTER COLUMN sent_at SET DEFAULT now();
DROP INDEX message_log_conversation;
CREATE INDEX message_log_conversation ON message_log (business_id, customer_id, sent_at);

-- Order proposals: delivery fee from the zone, and the inbound message that produced the proposal,
-- so re-running a turn (event retry) returns the same order instead of creating a second one.
ALTER TABLE customer_order
    ADD COLUMN delivery_zone_id   UUID REFERENCES delivery_zone (id),
    ADD COLUMN delivery_fee_minor BIGINT NOT NULL DEFAULT 0 CHECK (delivery_fee_minor >= 0),
    ADD COLUMN source_message_id  UUID REFERENCES message_log (id);
CREATE UNIQUE INDEX customer_order_source_message ON customer_order (source_message_id) WHERE source_message_id IS NOT NULL;
CREATE INDEX customer_order_customer ON customer_order (business_id, customer_id, created_at);

-- One row per conversation: the order being put together (before it is proposed) and the field we asked about.
CREATE TABLE conversation_state (
    business_id UUID        NOT NULL REFERENCES business (id),
    customer_id UUID        NOT NULL REFERENCES customer (id),
    draft       JSONB,                               -- CustomerIntent being completed through clarifying questions
    asked       TEXT,                                -- what the last clarifying question asked for
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, customer_id)
);

-- P3.4 handOffToSeller: conversations the seller should look at (the seller view comes in Phase 6).
CREATE TABLE handoff (
    id             UUID PRIMARY KEY,
    business_id    UUID        NOT NULL REFERENCES business (id),
    customer_id    UUID        NOT NULL REFERENCES customer (id),
    message_log_id UUID REFERENCES message_log (id),
    reason         TEXT        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at    TIMESTAMPTZ
);
CREATE INDEX handoff_open ON handoff (business_id, created_at) WHERE resolved_at IS NULL;
