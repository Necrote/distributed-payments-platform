-- =============================================================================================
-- V4 - an index for the outbox publisher's ordering rule.
--
-- Several instances publish at once, each locking a batch with FOR UPDATE SKIP LOCKED. That alone
-- can reorder one payment's events: instance A locks its payment.created, instance B skips that
-- row and takes payment.authorized, and B publishes first. The partition key keeps a payment's
-- events in one partition; it can't fix the order they arrive in.
--
-- So the publisher only takes a row when no EARLIER unpublished event exists for the same payment.
-- That check runs per candidate row, and this partial index answers it from unpublished rows only -
-- which stay few, however large the table grows.
-- =============================================================================================

CREATE INDEX idx_outbox_unpublished_aggregate
    ON outbox_events (aggregate_id, created_at)
    WHERE published_at IS NULL;

COMMENT ON COLUMN outbox_events.attempts IS
    'Publish attempts that FAILED. 0 on a row published first time. A growing number on an '
    'unpublished row is either a broker outage (many rows) or a message that can never be sent (one '
    'row) - the two look different in outbox depth, and that is the reason to watch it.';
