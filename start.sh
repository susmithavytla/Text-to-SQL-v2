#!/bin/sh
set -eu
cd "$(dirname "$0")"
if ! docker compose version >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  echo "Start Docker Desktop or another Docker engine with Compose, then run ./start.sh again." >&2
  exit 1
fi
for file in config/approvals.json config/demo-catalogs.json db/init/08-identities.sql; do
  [ -f "$file" ] || { echo "Missing $file. Run this script in a complete project." >&2; exit 1; }
done

# Never source or print .env. Keep all old credentials and fill in only absent settings.
umask 077
initial_mode=live
if [ -L .env ]; then echo "Use a private .env file, not a symbolic link." >&2; exit 1; fi
if [ ! -e .env ]; then
  (set -C; printf '# Private local demo credentials. Keep this file with the database volume.\n' > .env)
  echo "Created a private .env. Do not commit or share it."
  # Only a fresh, unconfigured demo opts into recordings. Never change an existing model choice.
  if [ -z "${MODEL_MODE:-}${MODEL_URL:-}${MODEL_NAME:-}${MODEL_KEY:-}" ] || [ "${MODEL_MODE:-}" = offline ]; then
    initial_mode=offline
    echo "Using the bundled offline examples. Set MODEL_MODE=live and configure your provider for new questions."
  fi
fi
chmod 600 .env
append_setting() {
  if ! grep -Eq "^[[:space:]]*(export[[:space:]]+)?$1[[:space:]]*=" .env; then
    if [ "$#" -eq 1 ]; then
      command -v openssl >/dev/null || { echo "Set $1 in .env or install OpenSSL." >&2; exit 1; }
      value=$(openssl rand -hex 24)
    else
      value=$2
    fi
    # Accommodate an existing file without a final newline.
    printf '\n%s=%s\n' "$1" "$value" >> .env
  fi
}
for key in POSTGRES_PASSWORD APP_DB_PASSWORD QUERY_DB_PASSWORD AUTH_DB_PASSWORD ADMIN_PASSWORD \
           CUSTOMER_PASSWORD CUSTOMER2_PASSWORD EMPLOYEE_PASSWORD EMPLOYEE2_PASSWORD TRAVELER_PASSWORD LIBRARIAN_PASSWORD; do
  append_setting "$key"
done
append_setting APP_PORT 8080
append_setting APP_LOG_LEVEL INFO
append_setting DEMO_CATALOGS true
append_setting AUTH_SEED_DEMO true
append_setting MODEL_MODE "$initial_mode"
append_setting LLM_PROVIDER compatible
append_setting MODEL_TIMEOUT_MS 10000
append_setting MODEL_MAX_RETRIES 1
append_setting MODEL_RETRY_DELAY_MS 1000
append_setting MODEL_OPEN_SECONDS 30
append_setting PLAN_CACHE_MAX_ENTRIES 256
append_setting PLAN_CACHE_TTL_SECONDS 900
append_setting CONVERSATION_MAX_ENTRIES 256
append_setting CONVERSATION_TTL_SECONDS 900
append_setting SEMANTIC_CACHE_ENABLED true
append_setting INTENT_CACHE_ENABLED true
append_setting SEMANTIC_CACHE_PROVIDER local
append_setting SEMANTIC_CACHE_MIN_SIMILARITY 0.86
append_setting EMBEDDING_URL ''
append_setting EMBEDDING_MODEL ''
append_setting EMBEDDING_KEY ''
append_setting MODEL_URL ''
append_setting MODEL_NAME ''
append_setting MODEL_KEY ''

# The official Postgres image only runs db/init on an empty volume.
docker compose up -d --wait --wait-timeout 120 db
installed=$(docker compose exec -T db psql -X -At -U registry_owner -d textsql -v ON_ERROR_STOP=1 \
  -c "SELECT count(*) FROM pg_roles WHERE rolname = 'question_reader'")
if [ "$installed" != 1 ]; then
  echo "This database has no question reader. No sample rows were added to the existing volume." >&2
  echo "For a previous empty banking demo only, run ./upgrade-demo.sh to load sample data and row policies." >&2
  echo "For any other database, ask its owner to review the data and provision the reader separately." >&2
  exit 2
fi
if [ "$(docker compose exec -T db psql -X -At -U registry_owner -d textsql -v ON_ERROR_STOP=1 \
  -c "SELECT to_regnamespace('library') IS NULL")" = t ]; then
  echo "The login scope view needs the library demo. Run ./upgrade-demo.sh on this older demo volume." >&2
  exit 2
fi
if [ "$(docker compose exec -T db psql -X -At -U registry_owner -d textsql -v ON_ERROR_STOP=1 \
  -c "SELECT to_regclass('identity_store.accounts') IS NULL")" = t ]; then
  echo "Installing the login directory in the existing demo database."
  docker compose exec -T db psql -X -q -U registry_owner -d textsql -v ON_ERROR_STOP=1 \
    -f /docker-entrypoint-initdb.d/08-identities.sql
fi
docker compose up --build -d app
endpoint=$(docker compose port app 8080)
if command -v curl >/dev/null; then
  count=0
  until [ "$(curl --max-time 3 -s -o /dev/null -w '%{http_code}' "http://$endpoint/actuator/health/readiness" || true)" = 200 ]; do
    count=$((count+1))
    if [ "$count" -ge 75 ]; then
      echo "The app is still unavailable. Check docker compose logs app db." >&2
      exit 1
    fi
    sleep 1
  done
  echo "Spring Boot and PostgreSQL are ready."
fi
# Inspect configuration inside the app container without copying any credentials into the terminal.
docker compose exec -T app sh -c '
  if [ "$MODEL_MODE" = offline ]; then
    echo "Offline recording mode. Set MODEL_MODE=live in .env to ask new questions."
  elif [ -z "$MODEL_NAME" ] || { [ "${LLM_PROVIDER:-compatible}" = compatible ] && [ -z "$MODEL_URL" ]; }; then
    echo "Live model setup required. Set LLM_PROVIDER and MODEL_NAME in .env, MODEL_KEY for cloud and MODEL_URL for compatible servers, then rerun ./start.sh."
  else
    echo "Live mode selected. The provider will be contacted when you ask a question."
  fi
'
echo "Sign in at http://$endpoint/login.html. Use admin to manage catalogs and logins."
echo "With sample logins enabled, try employee, customer or traveler. Publish the library sample before asking as librarian."
echo "Use Sign out to switch between logins."
echo "Initial demo passwords are in .env under each uppercase login name followed by _PASSWORD. Password resets persist in PostgreSQL."
