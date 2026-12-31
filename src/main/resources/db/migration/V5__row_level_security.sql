-- Phase SEC.2: tenant isolation in the database (docs/SECURITY_PLAN.md).
--
-- The app's connections run as oa_app (connection-init-sql), which only sees rows of the shop set for the current
-- transaction: set_config('app.tenant_id', <business id>, true). No shop set means no rows.
-- Cross-shop jobs (webhook queue, routing, login lookup, sign-up) switch to oa_platform for one transaction.
-- Flyway keeps running as the owner. In production, the login role the app uses must be granted both roles.

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'oa_app') THEN CREATE ROLE oa_app NOLOGIN; END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'oa_platform') THEN CREATE ROLE oa_platform NOLOGIN; END IF;
END $$;

GRANT USAGE ON SCHEMA public TO oa_app, oa_platform;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO oa_app, oa_platform;
REVOKE ALL ON flyway_schema_history FROM oa_app, oa_platform;
-- The webhook queue holds raw deliveries for every shop: platform only.
REVOKE ALL ON webhook_event FROM oa_app;
-- Tables added by later migrations get the same grants; each must also get RLS (TenantIsolationIntegrationTest checks).
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO oa_app, oa_platform;

CREATE FUNCTION app_tenant() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT NULLIF(current_setting('app.tenant_id', true), '')::uuid $$;

-- business: a shop sees only itself.
ALTER TABLE business ENABLE ROW LEVEL SECURITY;
ALTER TABLE business FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON business TO oa_app USING (id = app_tenant()) WITH CHECK (id = app_tenant());
CREATE POLICY platform_access ON business TO oa_platform USING (true) WITH CHECK (true);

-- Every table with a business_id.
DO $$
DECLARE t text;
BEGIN
    FOR t IN SELECT unnest(ARRAY[
        'customer', 'product', 'variant', 'customer_order', 'order_item', 'payment', 'message_log', 'audio_asset',
        'delivery_zone', 'conversation_state', 'handoff', 'whatsapp_account', 'seller_user'])
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I TO oa_app USING (business_id = app_tenant()) WITH CHECK (business_id = app_tenant())', t);
        EXECUTE format('CREATE POLICY platform_access ON %I TO oa_platform USING (true) WITH CHECK (true)', t);
    END LOOP;
END $$;
