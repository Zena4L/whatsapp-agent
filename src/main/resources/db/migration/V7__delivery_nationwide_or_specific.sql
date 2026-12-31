-- Phase D revision (D.7): a shop is either nationwide (sent by bus: a flat fee to take the parcel to the bus station
-- is on the order, the customer pays the bus or driver on arrival) or delivers to specific locations only
-- (delivery_zone rows). A nationwide shop can also list areas its own rider covers. Replaces V6's three-way rule
-- and region fees; settings are carried over where they map.

ALTER TABLE business
    ADD COLUMN delivery_coverage TEXT   NOT NULL DEFAULT 'NATIONWIDE'
        CHECK (delivery_coverage IN ('NATIONWIDE', 'SPECIFIC_LOCATIONS')),
    ADD COLUMN station_fee_minor BIGINT NOT NULL DEFAULT 0 CHECK (station_fee_minor >= 0);

-- "We don't deliver elsewhere" becomes specific locations; a flat fee for other places becomes the bus-station fee.
UPDATE business SET delivery_coverage = 'SPECIFIC_LOCATIONS' WHERE delivery_elsewhere = 'NONE';
UPDATE business SET station_fee_minor = delivery_elsewhere_fee_minor
WHERE delivery_elsewhere = 'FLAT' AND delivery_elsewhere_fee_minor IS NOT NULL;

ALTER TABLE business
    DROP CONSTRAINT business_flat_delivery_has_fee,
    DROP COLUMN delivery_elsewhere,
    DROP COLUMN delivery_elsewhere_fee_minor;

-- Region fees are gone: those rows stop applying (kept, inactive, because orders may point at them).
UPDATE delivery_zone SET active = FALSE WHERE kind = 'REGION';
ALTER TABLE delivery_zone DROP COLUMN kind;

-- On each order, delivery_location now holds the address as the customer wrote it, and delivery_by_bus says the
-- customer pays the bus fare on arrival. V6 orders kept the customer's words in delivery_said.
ALTER TABLE customer_order ADD COLUMN delivery_by_bus BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE customer_order SET delivery_by_bus = delivery_fee_on_arrival, delivery_location = coalesce(delivery_said, delivery_location)
WHERE delivery_said IS NOT NULL OR delivery_fee_on_arrival;
ALTER TABLE customer_order
    DROP COLUMN delivery_said,
    DROP COLUMN delivery_fee_on_arrival;
