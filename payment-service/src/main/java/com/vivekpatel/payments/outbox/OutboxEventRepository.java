package com.vivekpatel.payments.outbox;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Persistence for {@link OutboxEvent}. Written by {@link Outbox}; read by the publisher (next). */
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    /** How far behind publishing is. Served by the partial index on unpublished rows. */
    long countByPublishedAtIsNull();
}
