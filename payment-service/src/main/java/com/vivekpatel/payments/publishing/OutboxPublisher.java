package com.vivekpatel.payments.publishing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vivekpatel.payments.outbox.OutboxEvent;
import com.vivekpatel.payments.outbox.OutboxEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Drains the outbox: locks a batch of unpublished events, sends each to Kafka, and marks it
 * published - all in one transaction, so the rows stay locked while they're being sent and no
 * other instance can take them.
 *
 * <p><b>Publish-then-mark is not atomic, and that's correct.</b> If this instance sends an event and
 * crashes before the transaction commits, the row is still unpublished and will be sent again.
 * Delivery is at-least-once. The fix is not a distributed transaction between Kafka and PostgreSQL;
 * it's consumers that deduplicate on the event id. Every message carries one.
 *
 * <p><b>Each message:</b> the topic is the row's {@code event_type}, the key is its
 * {@code aggregate_id} (the payment id, so one payment's events share a partition), and the value is
 * the stored JSON as-is.
 *
 * <p><b>Failure handling.</b> A failed send increments the row's {@code attempts}, records
 * {@code last_error}, and stops the batch. Stopping on <i>any</i> failure is deliberate: a broker that
 * can't be reached fails in several shapes - a metadata timeout, but also, on the real stack, an
 * instant "no resolvable bootstrap urls" when the broker's hostname is gone - and an earlier version
 * that only recognised timeouts retried every row twice a second through an outage. A row that fails
 * for its own reasons doesn't stall the others either: the next batch takes rows with fewer failed
 * attempts first, so it goes to the back. The schedule backs off after a failed batch.
 *
 * <p>Lives outside the outbox and service packages on purpose: it's the one place that talks to
 * Kafka, and {@code NoBrokerOnThePaymentPathTest} keeps it that way.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventRepository rows;
    private final KafkaTemplate<String, Object> kafka;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int batchSize;
    private final long sendTimeoutMillis;
    private final Counter published;
    private final Counter failed;

    public OutboxPublisher(
            OutboxEventRepository rows,
            KafkaTemplate<String, Object> kafka,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meters,
            @Value("${payments.outbox.publisher.batch-size}") int batchSize,
            @Value("${spring.kafka.producer.properties.delivery.timeout.ms}") long sendTimeoutMillis) {
        this.rows = rows;
        this.kafka = kafka;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.batchSize = batchSize;
        this.sendTimeoutMillis = sendTimeoutMillis;
        this.published = meters.counter("outbox.published");
        this.failed = meters.counter("outbox.publish.failures");
    }

    /**
     * How one batch went. {@code full} means there may be more waiting right now;
     * {@code stoppedOnFailure} means a send failed and the rest of the batch wasn't tried.
     */
    public record BatchResult(int published, int failed, boolean stoppedOnFailure, boolean full) {
    }

    /**
     * Publishes one batch. Sends are sequential and each waits for the broker's acknowledgement
     * ({@code acks=all}) before the next: simple, keeps order within the batch, and fast enough here.
     * Under real load, sending the batch asynchronously and waiting once would be the next step.
     */
    @Transactional
    public BatchResult publishBatch() {
        List<OutboxEvent> batch = rows.lockNextBatch(batchSize);
        int sent = 0;
        String failure = null;
        for (OutboxEvent row : batch) {
            try {
                JsonNode payload = objectMapper.readTree(row.getPayload());
                kafka.send(row.getEventType(), row.getAggregateId().toString(), payload)
                        .get(sendTimeoutMillis, TimeUnit.MILLISECONDS);
                row.markPublished(Instant.now(clock).truncatedTo(ChronoUnit.MICROS));
                sent++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = "interrupted";
                row.recordFailure(failure);
                break;
            } catch (Exception e) {
                failure = describe(e);
                row.recordFailure(failure);
                break;
            }
        }
        int failures = failure == null ? 0 : 1;
        published.increment(sent);
        failed.increment(failures);
        if (failure != null) {
            log.warn("Outbox batch: {} published, then a send failed and the batch stopped: {}", sent, failure);
        } else if (sent > 0) {
            log.info("Outbox batch: {} published", sent);
        }
        return new BatchResult(sent, failures, failure != null, batch.size() == batchSize);
    }

    /**
     * What went wrong, for {@code last_error}: the outermost exception and the root cause. spring-kafka
     * wraps the useful part - "KafkaException: Send failed" says nothing; the root says which topic
     * and why. Found when a test expected the reason and got only the wrapper.
     */
    private static String describe(Throwable e) {
        Throwable outer = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        Throwable root = outer;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String outerText = outer.getClass().getSimpleName() + ": " + outer.getMessage();
        return root == outer
                ? outerText
                : outerText + "; caused by " + root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
