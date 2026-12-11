-- ledger-service's own schema. Runs as ledger_owner (spring.flyway.user), in schema `ledger`, which
-- infra/postgres/ledger-roles.sql creates. Until Day 25 these two tables were drafted in
-- payment-service's V1 and lived in its schema; payment-service V5 drops them there. Two services
-- writing one table is a shared database with extra steps.
--
-- The design is in LedgerEntry's javadoc: double entry, a balance invariant, append-only, and an
-- idempotent consumer. This file is the part of it the database enforces.

-- ---------------------------------------------------------------------------------------------
-- processed_events - how the consumer stays idempotent.
--
-- Kafka delivers at least once. The consumer inserts the event id here FIRST, in the same
-- transaction as the ledger entries, so a second delivery hits this primary key, rolls back and
-- posts nothing. At-least-once delivery plus this table is exactly-once business effects.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE ledger.processed_events (
    event_id     UUID        PRIMARY KEY,             -- the producer's outbox row id, carried in the message
    consumer     VARCHAR(64) NOT NULL,                -- which consumer processed it
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------------------------
-- ledger_entries - double-entry, append-only.
--
-- Every money movement is at least two rows, a debit and a credit of equal amount, in one
-- transaction, sharing a transaction_ref. For a capture:
--     DEBIT  CUSTOMER_RECEIVABLE   12500 INR
--     CREDIT MERCHANT_PAYABLE      12500 INR
-- and a refund posts the mirror image. The invariant, per transaction_ref and globally:
--     SUM(amount_minor) FILTER (WHERE direction = 'DEBIT')
--   = SUM(amount_minor) FILTER (WHERE direction = 'CREDIT')
-- A balance is that kind of query, never a stored column.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE ledger.ledger_entries (
    id              UUID         PRIMARY KEY,
    transaction_ref UUID         NOT NULL,
    payment_id      UUID         NOT NULL,
    account         VARCHAR(64)  NOT NULL,
    direction       VARCHAR(6)   NOT NULL,
    amount_minor    BIGINT       NOT NULL,
    currency        CHAR(3)      NOT NULL,
    event_id        UUID         NOT NULL,             -- the event that caused this line
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    -- The chart of accounts, kept deliberately tiny. A new account is a migration, on purpose.
    CONSTRAINT ledger_account_known
        CHECK (account IN ('CUSTOMER_RECEIVABLE', 'MERCHANT_PAYABLE', 'PLATFORM_FEE')),
    CONSTRAINT ledger_direction_known CHECK (direction IN ('DEBIT', 'CREDIT')),
    -- Amounts are positive; the sign lives in `direction`. Two ways to write one movement is one too many.
    CONSTRAINT ledger_amount_positive CHECK (amount_minor > 0)
);

CREATE INDEX idx_ledger_payment ON ledger.ledger_entries (payment_id);
CREATE INDEX idx_ledger_transaction ON ledger.ledger_entries (transaction_ref);
-- Belt and braces with processed_events: even if a code path skipped that check, one event can't
-- post the same account and direction twice.
CREATE UNIQUE INDEX uq_ledger_event_account_direction
    ON ledger.ledger_entries (event_id, account, direction);

-- ---------------------------------------------------------------------------------------------
-- Append-only, enforced by the database rather than by a comment.
--
-- The application connects as ledger_app, which can INSERT and SELECT and nothing else: an UPDATE,
-- DELETE or TRUNCATE fails with "permission denied". A correction is a new, reversing entry, so the
-- mistake and its fix both stay visible. processed_events is insert-only for the same reason: a
-- marker that could be deleted is a duplicate posting waiting to happen. (Pruning old markers, when
-- it's built, will be a separate job with its own role.)
--
-- What this does NOT stop: ledger_owner, which owns the tables, and a superuser. Migrations are
-- reviewed code; the running service is not either of them.
-- ---------------------------------------------------------------------------------------------
REVOKE ALL ON ledger.ledger_entries, ledger.processed_events FROM PUBLIC;
GRANT SELECT, INSERT ON ledger.ledger_entries TO ledger_app;
GRANT SELECT, INSERT ON ledger.processed_events TO ledger_app;
