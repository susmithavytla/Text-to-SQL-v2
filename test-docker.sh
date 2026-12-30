#!/bin/sh
set -eu
cd "$(dirname "$0")"
command -v openssl >/dev/null || { echo "OpenSSL is required to generate the temporary database passwords." >&2; exit 1; }
POSTGRES_PASSWORD=$(openssl rand -hex 24)
APP_DB_PASSWORD=$(openssl rand -hex 24)
QUERY_DB_PASSWORD=$(openssl rand -hex 24)
AUTH_DB_PASSWORD=$(openssl rand -hex 24)
export POSTGRES_PASSWORD APP_DB_PASSWORD QUERY_DB_PASSWORD AUTH_DB_PASSWORD
export COMPOSE_DISABLE_ENV_FILE=1
# A separate project with an in-memory PG data directory. Never point tests at the admin database.
name="catalog-test-$(openssl rand -hex 6)"
run_compose() { docker compose -p "$name" -f compose.test.yaml "$@"; }
trap 'run_compose down' EXIT
run_compose up --build --abort-on-container-exit --exit-code-from tests
