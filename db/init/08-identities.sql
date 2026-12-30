-- Run as the database owner after the domain migrations. Safe to rerun.
-- Keep the initial credential separate from the publisher and reporting passwords.
\getenv identity_password AUTH_DB_PASSWORD
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL identity_store.initial_password TO :'identity_password';

DO $bootstrap$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'identity_service') THEN
        IF length(current_setting('identity_store.initial_password')) < 12 THEN
            RAISE EXCEPTION 'Supply a private AUTH_DB_PASSWORD of at least 12 characters';
        END IF;
        EXECUTE format(
            'CREATE ROLE identity_service LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
             NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD %L',
            current_setting('identity_store.initial_password'));
    ELSIF EXISTS (
        SELECT FROM pg_roles r WHERE r.rolname = 'identity_service'
          AND (r.rolsuper OR r.rolbypassrls OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication
               OR r.rolinherit OR NOT r.rolcanlogin
               OR EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid))
    ) THEN
        RAISE EXCEPTION 'Unexpected privileges for identity_service';
    END IF;
END
$bootstrap$;
ALTER ROLE identity_service SET search_path = pg_catalog;
ALTER ROLE identity_service SET statement_timeout = '3s';

CREATE SCHEMA IF NOT EXISTS identity_store;
REVOKE ALL ON SCHEMA identity_store FROM PUBLIC, catalog_publisher, question_reader;
GRANT USAGE ON SCHEMA identity_store TO identity_service;

CREATE TABLE IF NOT EXISTS identity_store.accounts (
    username text PRIMARY KEY CHECK (username COLLATE "C" ~ '^[a-z][a-z0-9]{0,30}$'),
    password_hash text NOT NULL CHECK (
        password_hash COLLATE "C" ~ '^[$]2[aby][$]1[0-4][$][./A-Za-z0-9]{53}$'
    ),
    enabled boolean NOT NULL DEFAULT true,
    role text NOT NULL CHECK (role COLLATE "C" ~ '^[A-Z][A-Z0-9_]{0,62}$'),
    domain_id text,
    tenant_id bigint,
    subject_id bigint,
    unit_id bigint,
    revision uuid NOT NULL DEFAULT gen_random_uuid(),
    CONSTRAINT valid_account_scope CHECK ((
        (role = 'ADMIN' AND username = 'admin'
            AND num_nonnulls(domain_id, tenant_id, subject_id, unit_id) = 0)
        OR (role <> 'ADMIN' AND username <> 'admin'
            AND domain_id COLLATE "C" ~ '^[a-z][a-z0-9_-]{0,62}$'
            AND tenant_id > 0 AND num_nonnulls(subject_id, unit_id) = 1
            AND coalesce(subject_id, unit_id) > 0)
    ) IS TRUE)
);

-- Domain adapters belong to the operator. Expose only the IDs needed to confirm
-- membership. An owner can replace this view for a new domain without changing
-- the login code. Never overwrite a customized mapping during an upgrade.
DO $targets$
BEGIN
    IF to_regclass('identity_store.scope_targets') IS NULL THEN
        CREATE VIEW identity_store.scope_targets (domain_id, role, tenant_id, subject_id, unit_id)
            WITH (security_barrier = true) AS
            SELECT 'banking'::text, 'CUSTOMER'::text, bank_id, customer_id, NULL::bigint
                FROM banking.customers
            UNION ALL
            SELECT 'banking', 'EMPLOYEE', bank_id, NULL::bigint, branch_id
                FROM banking.branches
            UNION ALL
            SELECT 'travel', 'TRAVELER', org_key, traveler_no, NULL::bigint
                FROM travel.travelers
            UNION ALL
            SELECT DISTINCT 'library', 'LIBRARIAN', network_id, NULL::bigint, site_id
                FROM library.books;
    END IF;
END
$targets$;

CREATE OR REPLACE FUNCTION identity_store.validate_account() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $check$
BEGIN
    -- Revocation must remain possible after a subject or unit disappears.
    IF NEW.role <> 'ADMIN' AND (
        TG_OP = 'INSERT' OR NEW.enabled OR
        (NEW.domain_id, NEW.role, NEW.tenant_id, NEW.subject_id, NEW.unit_id)
            IS DISTINCT FROM (OLD.domain_id, OLD.role, OLD.tenant_id, OLD.subject_id, OLD.unit_id)
    ) AND NOT EXISTS (
        SELECT FROM identity_store.scope_targets t
        WHERE t.domain_id = NEW.domain_id AND t.role = NEW.role AND t.tenant_id = NEW.tenant_id
          AND t.subject_id IS NOT DISTINCT FROM NEW.subject_id
          AND t.unit_id IS NOT DISTINCT FROM NEW.unit_id
    ) THEN
        RAISE EXCEPTION 'Invalid account scope' USING ERRCODE = '23514';
    END IF;
    -- Keep existing sessions invalid even when a change is reversed.
    IF TG_OP = 'UPDATE' THEN NEW.revision := gen_random_uuid(); END IF;
    RETURN NEW;
END
$check$;
REVOKE ALL ON FUNCTION identity_store.validate_account() FROM PUBLIC;
CREATE OR REPLACE TRIGGER verify_identity BEFORE INSERT OR UPDATE ON identity_store.accounts
    FOR EACH ROW EXECUTE FUNCTION identity_store.validate_account();

REVOKE ALL ON ALL TABLES IN SCHEMA identity_store FROM PUBLIC, catalog_publisher, question_reader;
GRANT SELECT ON identity_store.accounts, identity_store.scope_targets TO identity_service;
GRANT INSERT (username, password_hash, enabled, role, domain_id, tenant_id, subject_id, unit_id),
      UPDATE (enabled, password_hash) ON identity_store.accounts TO identity_service;

-- The owner can rotate the administrator password. Runtime updates are limited
-- to question accounts, and cannot change role, tenant, domain or either ID.
ALTER TABLE identity_store.accounts ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lookup_account ON identity_store.accounts;
CREATE POLICY lookup_account ON identity_store.accounts FOR SELECT TO identity_service USING (true);
DROP POLICY IF EXISTS provision_account ON identity_store.accounts;
CREATE POLICY provision_account ON identity_store.accounts FOR INSERT TO identity_service
    WITH CHECK (true);
DROP POLICY IF EXISTS manage_question_accounts ON identity_store.accounts;
CREATE POLICY manage_question_accounts ON identity_store.accounts FOR UPDATE TO identity_service
    USING (role <> 'ADMIN') WITH CHECK (role <> 'ADMIN');
COMMIT;
