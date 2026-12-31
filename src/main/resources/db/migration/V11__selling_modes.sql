-- Phase C.2: how a product is sold, custom details on an order line, and quantity prices.
--   STOCK          counted stock, as before
--   ONE_OFF        one piece of each option (thrift); sold means gone
--   MADE_TO_ORDER  no stock count: ready in lead_days, at most daily_cap a day (when set)
--   PRE_ORDER      no stock count: arrives on arrives_on or in arrives_in_days; deposit_percent paid first
ALTER TABLE product
    ADD COLUMN selling_mode    TEXT    NOT NULL DEFAULT 'STOCK'
        CHECK (selling_mode IN ('STOCK', 'ONE_OFF', 'MADE_TO_ORDER', 'PRE_ORDER')),
    ADD COLUMN lead_days       INTEGER CHECK (lead_days BETWEEN 0 AND 365),
    ADD COLUMN daily_cap       INTEGER CHECK (daily_cap BETWEEN 1 AND 100000),
    ADD COLUMN arrives_in_days INTEGER CHECK (arrives_in_days BETWEEN 1 AND 365),
    ADD COLUMN arrives_on      DATE,
    ADD COLUMN deposit_percent INTEGER NOT NULL DEFAULT 0 CHECK (deposit_percent BETWEEN 0 AND 100),
    -- What the customer is asked for each line, in order ("Message on the cake"); their answer is kept word for word.
    ADD COLUMN detail_names    TEXT[]  NOT NULL DEFAULT '{}',
    -- [{"minQty": 6, "priceMinor": 2000}, ...]: the unit price once the order has at least minQty of this product.
    ADD COLUMN price_breaks    JSONB   NOT NULL DEFAULT '[]';

-- [{"name": "Message on the cake", "value": "Happy birthday Ama"}]
ALTER TABLE order_item ADD COLUMN details JSONB NOT NULL DEFAULT '[]';

-- Part of the total to pay before a pre-order is placed with the supplier (computed in code from deposit_percent).
ALTER TABLE customer_order ADD COLUMN deposit_minor BIGINT NOT NULL DEFAULT 0 CHECK (deposit_minor >= 0);

-- Details collected for the order being put together: [{"productCode": "CAKE", "name": "...", "value": "..."}].
ALTER TABLE conversation_state ADD COLUMN details JSONB;
