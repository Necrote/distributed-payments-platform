# ledger-service

Consumes payment events from Kafka and posts append-only double-entry ledger lines. It's idempotent
by construction, because Kafka delivers at least once. The design is in
`src/main/java/com/vivekpatel/ledger/domain/LedgerEntry.java`.

**Today (Day 25):**
- **Its own schema** (`ledger`) and migrations: `ledger_entries` and `processed_events`.
- **Two database roles:**
  - `ledger_owner` runs the migrations and owns the tables.
  - `ledger_app` is what the service connects as: INSERT and SELECT, nothing else. An UPDATE,
    DELETE or TRUNCATE on the ledger is a `permission denied` from PostgreSQL.
- **A startup check** (`AppendOnlyGuard`): the service won't start if its role could change or
  remove a ledger row.
- **No consumer yet** (Day 26).

**Run it** against the compose database (its `postgres-init` creates the roles and schema from
`../infra/postgres/ledger-roles.sql`):

```bash
docker compose up -d                      # from the repository root
cd ledger-service && mvn spring-boot:run  # port 8082
```

**Test it:** `mvn verify`. `LedgerSchemaIT` runs the same roles script in a throwaway PostgreSQL and
proves the boundary. It doesn't describe it.
