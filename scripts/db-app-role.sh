#!/usr/bin/env bash
# SEC.8: creates (or updates) the database login the app runs as: oa_runtime by default.
# It owns nothing and is a member of oa_app (subject to Row-Level Security) and oa_platform only, so a
# `RESET ROLE` can't give it the owner's rights. Flyway keeps using the owner (POSTGRES_USER).
#
# Needs in .env (or the environment): POSTGRES_USER / POSTGRES_DB (the owner), APP_DB_USER, APP_DB_PASSWORD.
# Local:      ./scripts/db-app-role.sh                 (runs psql inside the docker compose Postgres)
# Elsewhere:  PSQL="psql -h host -U owner -d db" ./scripts/db-app-role.sh
# Then set APP_DB_USER / APP_DB_PASSWORD for the app (and APP_DB_REQUIRE_LEAST_PRIVILEGE=true in production).
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -f .env ]]; then
  saved=$(export -p)
  set +u; set -a; source .env; set +a; set -u
  eval "$saved"
fi

: "${APP_DB_USER:=oa_runtime}"
if [[ -z "${APP_DB_PASSWORD:-}" ]]; then
  echo "Set APP_DB_PASSWORD in .env first (for example: openssl rand -base64 24)." >&2
  exit 1
fi
if [[ ! "$APP_DB_USER" =~ ^[a-z_][a-z0-9_]*$ ]]; then
  echo "APP_DB_USER must be a plain lower-case name." >&2
  exit 1
fi
if [[ "$APP_DB_USER" == "${POSTGRES_USER:-orderassistant}" ]]; then
  echo "APP_DB_USER must not be the owner (${POSTGRES_USER:-orderassistant})." >&2
  exit 1
fi

DB="${POSTGRES_DB:-orderassistant}"
OWNER="${POSTGRES_USER:-orderassistant}"
if [[ -z "${PSQL:-}" ]]; then
  CONTAINER=$(docker compose ps -q postgres)
  [[ -n "$CONTAINER" ]] || { echo "Start Postgres first: docker compose up -d" >&2; exit 1; }
  PSQL="docker exec -i $CONTAINER psql -U $OWNER -d $DB"
fi

# The password goes through stdin (a psql variable), never on a command line.
$PSQL -v ON_ERROR_STOP=1 -q -v app_user="$APP_DB_USER" -v db="$DB" <<SQL
\set app_password '$(printf "%s" "$APP_DB_PASSWORD" | sed "s/'/''/g")'
SELECT format('CREATE ROLE %I LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE', :'app_user')
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_user') \gexec
SELECT format('ALTER ROLE %I LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'app_user', :'app_password') \gexec
SELECT format('GRANT oa_app, oa_platform TO %I', :'app_user') \gexec
SELECT format('GRANT CONNECT ON DATABASE %I TO %I', :'db', :'app_user') \gexec
SQL
echo "Database login $APP_DB_USER is ready: it owns nothing and can only act as oa_app / oa_platform."
