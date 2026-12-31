-- Phase C.4: the seller's shop rules, edited on the Settings page and read only by code (never put in a prompt as an
-- instruction). Typed as com.orderassistant.shop.ShopRules; missing keys take that class's defaults.
ALTER TABLE business ADD COLUMN rules JSONB NOT NULL DEFAULT '{}';

-- Delivery or pickup, chosen by the customer when the shop offers both.
ALTER TABLE conversation_state ADD COLUMN pickup BOOLEAN;
ALTER TABLE customer_order ADD COLUMN pickup BOOLEAN NOT NULL DEFAULT FALSE;
