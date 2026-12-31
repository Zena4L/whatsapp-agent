-- P4.1 review: one audio_asset row per message, so a retried turn reuses what was heard instead of adding rows.
DELETE FROM audio_asset a USING audio_asset b
WHERE a.message_log_id = b.message_log_id AND (a.created_at, a.id) > (b.created_at, b.id);
CREATE UNIQUE INDEX audio_asset_message ON audio_asset (message_log_id);

-- Review: an option removed while still on an order is retired, so it can't come back on sale when that order is
-- cancelled (it used to keep stock = reserved, and a cancel released the reservation and left stock to sell).
ALTER TABLE variant ADD COLUMN active BOOLEAN NOT NULL DEFAULT TRUE;
