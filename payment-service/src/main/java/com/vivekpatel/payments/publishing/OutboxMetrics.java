package com.vivekpatel.payments.publishing;

import com.vivekpatel.payments.outbox.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Outbox depth, and the age of its oldest unpublished event.
 *
 * <p>Depth is the leading indicator that publishing has stalled. Payments keep succeeding while the
 * broker is down - that's the point of the outbox - so nothing else shows the problem: no errors,
 * no failed requests, just events quietly piling up. Depth that only grows means the publisher is
 * stuck; depth that's flat but non-zero with a rising oldest age means one row that can never be
 * sent.
 *
 * <p>Each value is a query run when the metric is read, not on a timer. At
 * {@code /actuator/metrics/outbox.unpublished}; Prometheus scraping and alerts are Phase 6.
 */
@Component
public class OutboxMetrics {

    public OutboxMetrics(OutboxEventRepository rows, MeterRegistry meters, Clock clock) {
        Gauge.builder("outbox.unpublished", rows, OutboxEventRepository::countByPublishedAtIsNull)
                .description("Events recorded in the outbox and not yet acknowledged by Kafka")
                .register(meters);
        Gauge.builder("outbox.oldest.unpublished.age", rows, r -> r.oldestUnpublishedCreatedAt()
                        .map(oldest -> Duration.between(oldest, Instant.now(clock)).toMillis() / 1000.0)
                        .orElse(0.0))
                .description("Seconds the oldest unpublished event has been waiting; 0 when none")
                .baseUnit("seconds")
                .register(meters);
    }
}
