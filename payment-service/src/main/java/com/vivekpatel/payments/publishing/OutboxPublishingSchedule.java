package com.vivekpatel.payments.publishing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the publisher on a timer: every {@code poll-interval-ms} after the last run finished, drain
 * until the outbox is empty, a send fails, or nothing more is ready.
 *
 * <p>Every instance runs this. That's safe because {@link OutboxPublisher} locks its batch with
 * {@code SKIP LOCKED}: instances take different rows, never the same one, and never wait for each
 * other. No leader election, no coordination.
 *
 * <p><b>Backs off after a failed batch:</b> 1s, 2s, 4s... up to 30s, reset by the first success. A
 * broker outage then costs a few failed sends a minute, not two a second - the first run on the real
 * stack without this logged a warning and bumped {@code attempts} every 500ms.
 *
 * <p>Off in the {@code test} profile, so tests that look at unpublished rows aren't racing it; tests
 * of the publisher call it directly.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "payments.outbox.publisher.enabled", havingValue = "true")
public class OutboxPublishingSchedule {

    static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    private final OutboxPublisher publisher;
    private final Clock clock;
    private int consecutiveFailures;
    private Instant notBefore = Instant.MIN;

    public OutboxPublishingSchedule(OutboxPublisher publisher, Clock clock) {
        this.publisher = publisher;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${payments.outbox.publisher.poll-interval-ms}")
    void drain() {
        if (Instant.now(clock).isBefore(notBefore)) {
            return;
        }
        OutboxPublisher.BatchResult result;
        do {
            result = publisher.publishBatch();
        } while (result.full() && !result.stoppedOnFailure() && result.published() > 0);

        if (result.stoppedOnFailure()) {
            consecutiveFailures++;
            notBefore = Instant.now(clock).plus(backoff(consecutiveFailures));
        } else {
            consecutiveFailures = 0;
            notBefore = Instant.MIN;
        }
    }

    /** 1s doubled per consecutive failure, capped at 30s. */
    static Duration backoff(int consecutiveFailures) {
        int doublings = Math.min(consecutiveFailures - 1, 5);
        Duration delay = FIRST_BACKOFF.multipliedBy(1L << doublings);
        return delay.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : delay;
    }
}
