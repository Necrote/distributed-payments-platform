package com.vivekpatel.payments.outbox;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/** Persistence for {@link OutboxEvent}. Written by {@link Outbox}; drained by the publisher. */
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    /** How far behind publishing is. Served by the partial index on unpublished rows. */
    long countByPublishedAtIsNull();

    /** When the oldest unpublished event was recorded: how long the backlog has been waiting. */
    @Query("select min(e.createdAt) from OutboxEvent e where e.publishedAt is null")
    Optional<Instant> oldestUnpublishedCreatedAt();

    /**
     * Locks the next batch to publish, skipping rows another instance already has locked.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} is what lets several instances drain the outbox at once:
     * each takes rows nobody else holds, nobody waits, and no row goes to two of them. The locks
     * last until the caller's transaction ends - which is why that transaction must be short.
     *
     * <p>The {@code NOT EXISTS} keeps one payment's events in order across instances: a row is only
     * taken when no earlier event for the same payment is still unpublished. Without it, one
     * instance could lock a payment's {@code created} event while another published its
     * {@code authorized} event first. The cost: a payment's next event waits for the publish that
     * came before it, so a payment with three pending events drains one per batch.
     *
     * <p>Ordered by {@code attempts} first, then age. Rows that have already failed go to the back,
     * so one that can never be sent - a mistyped topic fails exactly like a dead broker - can't sit
     * at the front of every batch and stall everything behind it.
     */
    @Query(value = """
            SELECT o.* FROM outbox_events o
            WHERE o.published_at IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM outbox_events earlier
                  WHERE earlier.aggregate_id = o.aggregate_id
                    AND earlier.published_at IS NULL
                    AND earlier.created_at < o.created_at)
            ORDER BY o.attempts, o.created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockNextBatch(int limit);
}
