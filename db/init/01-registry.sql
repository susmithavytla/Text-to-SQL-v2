-- One-time migration, run by the owner. Keep this schema out of the query role.
-- Uploads describe approved data sources. They do not create tables or grant access.
BEGIN;
CREATE SCHEMA platform;
REVOKE ALL ON SCHEMA platform FROM PUBLIC;

-- Store the complete, validated package once. Derive its key from the JSON.
CREATE TABLE platform.domain_versions (
    catalog     jsonb NOT NULL,
    domain_id   text GENERATED ALWAYS AS (catalog #>> '{domain,id}') STORED,
    version     integer GENERATED ALWAYS AS ((catalog ->> 'version')::integer) STORED,
    created_at  timestamptz NOT NULL DEFAULT current_timestamp,
    PRIMARY KEY (domain_id, version),
    CONSTRAINT valid_identity CHECK (
        jsonb_typeof(catalog #> '{domain,id}') = 'string'
        AND domain_id ~ '^[a-z][a-z0-9_-]{0,62}$'
        AND jsonb_typeof(catalog -> 'version') = 'number' AND version > 0
    ),
    CONSTRAINT valid_envelope CHECK ((
        jsonb_typeof(catalog) = 'object'
        AND jsonb_typeof(catalog #> '{domain,name}') = 'string'
        AND length(btrim(catalog #>> '{domain,name}')) > 0
        AND jsonb_typeof(catalog -> 'sourceRef') = 'string'
        AND (catalog ->> 'sourceRef') ~ '^[a-z][a-z0-9_]{0,62}$'
        AND jsonb_typeof(catalog -> 'schema') = 'string'
        AND (catalog ->> 'schema') ~ '^[a-z][a-z0-9_]{0,62}$'
        AND catalog ->> 'dialect' = 'POSTGRESQL'
        AND jsonb_typeof(catalog -> 'tables') = 'array'
        AND jsonb_array_length(catalog -> 'tables') > 0
        AND jsonb_typeof(catalog -> 'relationships') = 'array'
        AND jsonb_typeof(catalog -> 'businessDefinitions') = 'array'
        AND jsonb_array_length(catalog -> 'businessDefinitions') > 0
        AND jsonb_typeof(catalog -> 'security') = 'object'
        AND jsonb_typeof(catalog #> '{security,roles}') = 'array'
        AND jsonb_array_length(catalog #> '{security,roles}') > 0
        AND jsonb_typeof(catalog #> '{security,maximumRows}') = 'number'
        AND (catalog #>> '{security,maximumRows}')::integer BETWEEN 1 AND 200
    ) IS TRUE)
);

-- A version is inactive until selected. Only one selection is possible per domain.
CREATE TABLE platform.active_domains (
    domain_id text PRIMARY KEY,
    version integer NOT NULL,
    FOREIGN KEY (domain_id, version)
        REFERENCES platform.domain_versions (domain_id, version)
);

CREATE VIEW platform.active_catalogs AS
SELECT v.domain_id, v.version, v.catalog
FROM platform.active_domains a
JOIN platform.domain_versions v USING (domain_id, version);
REVOKE ALL ON ALL TABLES IN SCHEMA platform FROM PUBLIC;
COMMIT;

-- Suggested application privileges (create deployment roles separately).
-- Catalog publisher: USAGE on platform, SELECT and INSERT on domain_versions,
-- SELECT, INSERT and UPDATE on active_domains. No UPDATE or DELETE on history.
-- Metadata reader: USAGE on platform and SELECT on active_catalogs only.
-- Business query roles: no platform privileges, only approved source tables with RLS.
--
-- Example Spring JDBC statements. Validate the ENTIRE package and authorize its
-- domain, source, schema, version and role limits before publishing. Serialize
-- publication per domain. A stale version or conflict rolls back the transaction.
--
-- BEGIN;
-- INSERT INTO platform.domain_versions(catalog) VALUES (CAST(:catalog AS jsonb))
-- RETURNING domain_id, version;
-- Use the returned values for the next two bindings. Require one affected row.
-- INSERT INTO platform.active_domains AS a(domain_id, version) VALUES (:id, :version)
-- ON CONFLICT (domain_id) DO UPDATE SET version = EXCLUDED.version
-- WHERE a.version < EXCLUDED.version;
-- COMMIT;
--
-- After authenticating the user and checking the domain grant, fetch once per request:
-- SELECT version, catalog FROM platform.active_catalogs WHERE domain_id = :id;
