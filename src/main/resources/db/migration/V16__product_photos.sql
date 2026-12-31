-- Phase C.7: product photos (one per product, resized to at most 512 px JPEG on upload) and what the assistant made of
-- a customer's photo. The customer's photo itself is not kept: only its hash, size and the matched product, so a
-- retried turn doesn't ask the model again.
CREATE TABLE product_photo (
    product_id   UUID        PRIMARY KEY REFERENCES product (id) ON DELETE CASCADE,
    business_id  UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    mime_type    TEXT        NOT NULL,
    bytes        BYTEA       NOT NULL,
    sha256       TEXT        NOT NULL,
    uploaded_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX product_photo_business ON product_photo (business_id);

CREATE TABLE photo_match (
    message_log_id UUID        PRIMARY KEY REFERENCES message_log (id) ON DELETE CASCADE,
    business_id    UUID        NOT NULL REFERENCES business (id) ON DELETE CASCADE,
    sha256         TEXT,
    size_bytes     BIGINT,
    product_code   TEXT,                          -- the product the model was sure of, checked to exist; null = not sure
    candidates     TEXT[]      NOT NULL DEFAULT '{}', -- other possible product codes, checked, best first
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

DO $$
DECLARE t text;
BEGIN
    FOR t IN SELECT unnest(ARRAY['product_photo', 'photo_match'])
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I TO oa_app USING (business_id = app_tenant()) WITH CHECK (business_id = app_tenant())', t);
        EXECUTE format('CREATE POLICY platform_access ON %I TO oa_platform USING (true) WITH CHECK (true)', t);
    END LOOP;
END $$;
