package com.vivekpatel.payments.outbox;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/**
 * One row in {@code outbox_events}: an event that has happened and not yet been published - or, once
 * {@code published_at} is set, one that has.
 *
 * <p>The id is the event's own {@code eventId}, so it is also what a consumer deduplicates on: the
 * same id travels from this row, through Kafka, into the consumer's {@code processed_events}.
 */
@Entity
@Table(name = "outbox_events")
public class OutboxEvent implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /** {@code PAYMENT} today; {@code REFUND} once refunds have their own events. */
    @Column(name = "aggregate_type", nullable = false, updatable = false, length = 32)
    private String aggregateType;

    /** The payment id: also the Kafka key, so one payment's events stay in order. */
    @Column(name = "aggregate_id", nullable = false, updatable = false)
    private UUID aggregateId;

    /** The topic it will be published to, e.g. {@code payment.authorized}. */
    @Column(name = "event_type", nullable = false, updatable = false, length = 64)
    private String eventType;

    /**
     * The event as JSON. Stored as {@code JSONB}, which reorders keys and normalises whitespace, so
     * what comes back out is the same document but not the same bytes Jackson wrote. Consumers
     * parse JSON, so that's fine; nothing may compare payloads as strings.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, updatable = false)
    private String payload;

    /** {@code null} until the broker has acknowledged it. */
    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "last_error", length = 512)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** No version column, and the id is ours: see {@code IdempotencyKey} for why this exists. */
    @Transient
    private boolean isNew = true;

    /** Required by JPA. Do not use in application code. */
    protected OutboxEvent() {
    }

    static OutboxEvent unpublished(
            UUID eventId, String aggregateType, UUID aggregateId, String eventType, String payload, Instant createdAt) {
        OutboxEvent row = new OutboxEvent();
        row.id = eventId;
        row.aggregateType = aggregateType;
        row.aggregateId = aggregateId;
        row.eventType = eventType;
        row.payload = payload;
        row.attempts = 0;
        row.createdAt = createdAt;
        return row;
    }

    /** The broker acknowledged it. Called by the publisher, inside the transaction holding its lock. */
    public void markPublished(Instant at) {
        this.publishedAt = at;
    }

    /**
     * A publish attempt failed. The row stays unpublished and will be tried again. The error is
     * truncated to the column's 512 characters: losing the end of a stack message is better than
     * failing the update that records it.
     */
    public void recordFailure(String error) {
        this.attempts++;
        String message = error == null ? "unknown" : error;
        this.lastError = message.length() > 512 ? message.substring(0, 512) : message;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public String getAggregateType() {
        return aggregateType;
    }

    public UUID getAggregateId() {
        return aggregateId;
    }

    public String getEventType() {
        return eventType;
    }

    public String getPayload() {
        return payload;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }

    public int getAttempts() {
        return attempts;
    }

    public String getLastError() {
        return lastError;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
