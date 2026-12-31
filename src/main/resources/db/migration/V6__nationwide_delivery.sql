-- Phase D: nationwide delivery. Local areas and region fees share delivery_zone; every shop has a rule for
-- places it hasn't priced. Default "paid on arrival": no shop is left unable to deliver (Decision Log).

ALTER TABLE delivery_zone
    ADD COLUMN kind TEXT NOT NULL DEFAULT 'AREA' CHECK (kind IN ('AREA', 'REGION'));

ALTER TABLE business
    ADD COLUMN delivery_elsewhere           TEXT   NOT NULL DEFAULT 'ON_ARRIVAL'
        CHECK (delivery_elsewhere IN ('FLAT', 'ON_ARRIVAL', 'NONE')),
    ADD COLUMN delivery_elsewhere_fee_minor BIGINT CHECK (delivery_elsewhere_fee_minor >= 0),
    ADD CONSTRAINT business_flat_delivery_has_fee
        CHECK (delivery_elsewhere <> 'FLAT' OR delivery_elsewhere_fee_minor IS NOT NULL);

-- On each order: the customer's own words, the region we understood, the pin if they sent one,
-- and whether the fee is paid on arrival (then delivery_fee_minor is 0 and the total covers the goods only).
ALTER TABLE customer_order
    ADD COLUMN delivery_said           TEXT,
    ADD COLUMN delivery_region         TEXT,
    ADD COLUMN delivery_lat            DOUBLE PRECISION,
    ADD COLUMN delivery_lng            DOUBLE PRECISION,
    ADD COLUMN delivery_fee_on_arrival BOOLEAN NOT NULL DEFAULT FALSE;

-- The location pin behind the draft order's delivery place, until the order is proposed.
ALTER TABLE conversation_state
    ADD COLUMN pin JSONB;
