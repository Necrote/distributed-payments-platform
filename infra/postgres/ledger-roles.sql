-- ledger-service's roles and schema. Run once per database, as a superuser, before ledger-service
-- first starts. Idempotent, so it's safe to run on every `docker compose up` (postgres-init does),
-- and the ledger-service tests run the same file in their container.
--
-- Why two roles, not one:
--   ledger_owner  owns the schema and the tables, and runs the Flyway migrations (DDL).
--   ledger_app    is what the running service connects as: INSERT and SELECT, nothing else.
-- A table's OWNER can always UPDATE and DELETE it - a GRANT can't take that away. So "append-only,
-- enforced by the database" is only true if the application is NOT the owner. One role would make
-- the GRANT decoration.
--
-- Local development credentials, like payments/payments for the database itself. Not for production,
-- where these come from a secret store and the passwords are not the role names.

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledger_owner') THEN
        CREATE ROLE ledger_owner LOGIN PASSWORD 'ledger_owner';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledger_app') THEN
        CREATE ROLE ledger_app LOGIN PASSWORD 'ledger_app';
    END IF;
END
$$;

-- The schema belongs to the migration role. Flyway is told not to create it, so a misconfigured
-- service fails at startup rather than creating a schema owned by whoever it happened to connect as.
CREATE SCHEMA IF NOT EXISTS ledger AUTHORIZATION ledger_owner;
ALTER SCHEMA ledger OWNER TO ledger_owner;

-- Nobody else gets into the schema. The application role may look up objects in it (USAGE), but not
-- create any (no CREATE); table-level grants come from the migration that creates each table.
REVOKE ALL ON SCHEMA ledger FROM PUBLIC;
GRANT USAGE ON SCHEMA ledger TO ledger_app;
