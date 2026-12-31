-- Phase C.6: the kind of shop the seller started from (com.orderassistant.shop.ShopType), for the product form's
-- defaults. Null for shops created before presets; the preset's settings themselves live in rules/voice/messages.
ALTER TABLE business ADD COLUMN shop_type TEXT;
