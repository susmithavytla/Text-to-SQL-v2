-- The official PostgreSQL container runs this file using psql on a new volume.
\getenv publisher_password APP_DB_PASSWORD
BEGIN;
CREATE ROLE catalog_publisher LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS
    PASSWORD :'publisher_password';
GRANT USAGE ON SCHEMA platform TO catalog_publisher;
GRANT SELECT, INSERT (catalog) ON platform.domain_versions TO catalog_publisher;
GRANT SELECT, INSERT, UPDATE (version) ON platform.active_domains TO catalog_publisher;
GRANT SELECT ON platform.active_catalogs TO catalog_publisher;
-- No business schema usage or row access. Inspection queries use pg_catalog only.
COMMIT;
