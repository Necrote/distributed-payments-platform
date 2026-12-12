-- ledger_entries and processed_events were drafted in V1 so the whole data model was visible in one
-- place. They were never this service's: ledger-service owns them now, in its own schema (`ledger`)
-- and its own migrations, written to only by its own role. Two services writing one table is a
-- shared database with extra steps - neither service can change "its" table without the other.
--
-- V1 can't be edited (Flyway checksums applied migrations), so the tables are dropped here. Nothing
-- in payment-service ever wrote to them. A drop that would lose rows refuses instead: if either
-- table has data, something wrote to it that shouldn't have, and that needs a person, not a migration.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.ledger_entries) OR EXISTS (SELECT 1 FROM public.processed_events) THEN
        RAISE EXCEPTION 'public.ledger_entries or public.processed_events has rows; not dropping them';
    END IF;
END
$$;

DROP TABLE public.processed_events;
DROP TABLE public.ledger_entries;
