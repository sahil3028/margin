#!/bin/sh
set -eu

: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${POSTGRES_USER:?POSTGRES_USER is required}"
: "${MARGIN_MIGRATOR_PASSWORD:?MARGIN_MIGRATOR_PASSWORD is required}"
: "${MARGIN_APP_PASSWORD:?MARGIN_APP_PASSWORD is required}"

psql \
  --set=ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname "$POSTGRES_DB" \
  --set=database_name="$POSTGRES_DB" \
  --set=migrator_password="$MARGIN_MIGRATOR_PASSWORD" \
  --set=app_password="$MARGIN_APP_PASSWORD" <<'SQL'
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

SELECT format(
  'CREATE ROLE margin_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L',
  :'migrator_password'
)
WHERE NOT EXISTS (
  SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = 'margin_migrator'
)
\gexec
SELECT format('ALTER ROLE margin_migrator PASSWORD %L', :'migrator_password')
\gexec
ALTER ROLE margin_migrator NOSUPERUSER NOCREATEDB NOCREATEROLE;

SELECT format(
  'CREATE ROLE margin_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS PASSWORD %L',
  :'app_password'
)
WHERE NOT EXISTS (
  SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = 'margin_app'
)
\gexec
SELECT format('ALTER ROLE margin_app PASSWORD %L', :'app_password')
\gexec
ALTER ROLE margin_app NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;

GRANT CONNECT ON DATABASE :"database_name" TO margin_migrator;
GRANT CONNECT ON DATABASE :"database_name" TO margin_app;
GRANT CREATE, USAGE ON SCHEMA public TO margin_migrator;
GRANT USAGE ON SCHEMA public TO margin_app;

ALTER DEFAULT PRIVILEGES FOR ROLE margin_migrator IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO margin_app;
ALTER DEFAULT PRIVILEGES FOR ROLE margin_migrator IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO margin_app;
SQL

