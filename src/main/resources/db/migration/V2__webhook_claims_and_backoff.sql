-- Review fixes (2026-12-31).
-- webhook_event: a worker claims an event by setting locked_until (a lease), so two workers never
-- process the same event; a failed event waits until next_attempt_at (exponential backoff).
ALTER TABLE webhook_event
    ADD COLUMN locked_until    TIMESTAMPTZ,
    ADD COLUMN next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now();

DROP INDEX webhook_event_pending;
CREATE INDEX webhook_event_pending ON webhook_event (next_attempt_at, received_at) WHERE status = 'PENDING';

-- message_log: only the worker holding the claim runs the handler for an inbound message.
ALTER TABLE message_log ADD COLUMN claimed_until TIMESTAMPTZ;
