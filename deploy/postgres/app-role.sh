#!/bin/sh
# Creates or updates the least-privileged role the application uses at runtime.
# Liquibase migrations keep using the database owner. Safe to run on every start.
set -eu

PGPASSWORD="$(cat /run/secrets/DB_PASSWORD)"
export PGPASSWORD
APP_PASSWORD="$(cat /run/secrets/DB_APP_PASSWORD)"

if [ "${#APP_PASSWORD}" -lt 12 ]; then
    echo "DB_APP_PASSWORD must contain at least 12 characters." >&2
    exit 1
fi

psql --no-psqlrc -v ON_ERROR_STOP=1 -v app_password="$APP_PASSWORD" <<'SQL'
SELECT 'CREATE ROLE translator_app LOGIN'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'translator_app')
\gexec
ALTER ROLE translator_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION
    PASSWORD :'app_password';

REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE translator TO translator_app;
GRANT USAGE ON SCHEMA public TO translator_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO translator_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO translator_app;
ALTER DEFAULT PRIVILEGES FOR ROLE translator IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO translator_app;
ALTER DEFAULT PRIVILEGES FOR ROLE translator IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO translator_app;

-- Migration history belongs to Liquibase only.
SELECT format('REVOKE ALL ON %s FROM translator_app', table_name)
FROM (VALUES ('databasechangelog'), ('databasechangeloglock')) AS history(table_name)
WHERE to_regclass(table_name) IS NOT NULL
\gexec
SQL
echo "Application database role is ready."
