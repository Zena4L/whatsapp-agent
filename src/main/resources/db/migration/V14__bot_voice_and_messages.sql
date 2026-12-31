-- Phase C.5: the assistant's voice (bot name, tone, emoji, reply language, sign-off; com.orderassistant.shop.BotVoice)
-- and the seller's own wording for customer messages ({"CONFIRMED": "...", ...}; keys are com.orderassistant.shop.MessageKey).
-- A message with no entry uses the default wording. Both are only read by code; the wording is never sent to the LLM.
ALTER TABLE business
    ADD COLUMN voice    JSONB NOT NULL DEFAULT '{}',
    ADD COLUMN messages JSONB NOT NULL DEFAULT '{}';
