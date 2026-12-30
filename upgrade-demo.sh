#!/bin/sh
# Explicit opt-in for local demonstration volumes only. Never migrate production data with this script.
set -eu
cd "$(dirname "$0")"
if [ ! -f .env ] || ! grep -q '^QUERY_DB_PASSWORD=' .env || ! grep -q '^AUTH_DB_PASSWORD=' .env; then
  echo "Run ./start.sh first to configure your existing demo." >&2
  exit 1
fi
psql_demo() {
  docker compose exec -T db psql -X -v ON_ERROR_STOP=1 -U registry_owner -d textsql "$@"
}
installed=$(psql_demo -At -c "SELECT count(*) FROM pg_roles WHERE rolname = 'question_reader'")
library=$(psql_demo -At -c "SELECT to_regnamespace('library') IS NOT NULL")
if [ "$installed" = 1 ] && [ "$library" = t ]; then
  echo "The question reader and library schema already exist. Checking the login directory."
  exec ./start.sh
fi
# Run only missing steps in one transaction. Never seed an existing business schema.
migration=''
if [ "$installed" != 1 ]; then
  migration=$(cat <<'SQL'
LOCK TABLE banking.banks IN SHARE ROW EXCLUSIVE MODE;
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM banking.banks) THEN
    RAISE EXCEPTION 'This banking schema contains data. Automatic demo upgrade refused.';
  END IF;
END;
$$;
SQL
)
  initial=$(sed -e '/^BEGIN;$/d' -e '/^COMMIT;$/d' db/init/05-demo-data.sql db/init/06-question-reader.sql)
  migration="$migration
$initial"
fi
if [ "$library" = f ]; then
  extra=$(sed -e '/^BEGIN;$/d' -e '/^COMMIT;$/d' db/init/07-library.sql)
  migration="$migration
$extra"
fi
psql_demo --single-transaction --file=- <<SQL
SET LOCAL lock_timeout = '5s';
$migration
SQL
echo "Installed missing demo tables and policies. Existing catalog history is preserved."
exec ./start.sh
