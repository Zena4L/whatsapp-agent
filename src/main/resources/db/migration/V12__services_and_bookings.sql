-- Phase C.3: services booked into a time slot (braiding, nails, make-up, repairs).
ALTER TABLE product DROP CONSTRAINT product_selling_mode_check;
ALTER TABLE product ADD CONSTRAINT product_selling_mode_check
    CHECK (selling_mode IN ('STOCK', 'ONE_OFF', 'MADE_TO_ORDER', 'PRE_ORDER', 'SERVICE'));
ALTER TABLE product
    ADD COLUMN duration_minutes INTEGER CHECK (duration_minutes BETWEEN 5 AND 1440),
    -- Where a service is done: at the shop, at the customer's home (in the shop's own areas), or either.
    ADD COLUMN service_at       TEXT    NOT NULL DEFAULT 'SHOP' CHECK (service_at IN ('SHOP', 'HOME', 'BOTH'));

-- When the shop takes bookings: [{"day": 1, "open": "09:00", "close": "18:00"}, ...] (ISO day, 1 = Monday, Ghana time),
-- and how many customers it can serve at the same time.
ALTER TABLE business
    ADD COLUMN opening_hours    JSONB   NOT NULL DEFAULT '[]',
    ADD COLUMN service_capacity INTEGER NOT NULL DEFAULT 1 CHECK (service_capacity BETWEEN 1 AND 50);

-- A booked order's time and place. Confirmed bookings make a slot busy.
ALTER TABLE customer_order
    ADD COLUMN scheduled_at     TIMESTAMPTZ,
    ADD COLUMN scheduled_end    TIMESTAMPTZ,
    ADD COLUMN service_location TEXT CHECK (service_location IN ('SHOP', 'HOME')),
    ADD CONSTRAINT customer_order_schedule CHECK ((scheduled_at IS NULL) = (scheduled_end IS NULL) AND (scheduled_end IS NULL OR scheduled_end > scheduled_at));
CREATE INDEX customer_order_schedule_idx ON customer_order (business_id, scheduled_at) WHERE scheduled_at IS NOT NULL;

-- The booking being put together: {"start": "2027-01-09T10:00", "atHome": false}.
ALTER TABLE conversation_state ADD COLUMN booking JSONB;
