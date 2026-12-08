package com.vivekpatel.payments.publishing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class OutboxPublishingScheduleTest {

    private final OutboxPublisher publisher = mock(OutboxPublisher.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-26T10:00:00Z"));
    private final OutboxPublishingSchedule schedule = new OutboxPublishingSchedule(publisher, clock);

    private static final OutboxPublisher.BatchResult FAILED = new OutboxPublisher.BatchResult(0, 1, true, false);
    private static final OutboxPublisher.BatchResult EMPTY = new OutboxPublisher.BatchResult(0, 0, false, false);
    private static final OutboxPublisher.BatchResult FULL = new OutboxPublisher.BatchResult(100, 0, false, true);
    private static final OutboxPublisher.BatchResult LAST = new OutboxPublisher.BatchResult(30, 0, false, false);

    @Test
    void backoffDoublesFromOneSecondAndStopsAtThirty() {
        assertThat(OutboxPublishingSchedule.backoff(1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(OutboxPublishingSchedule.backoff(2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(OutboxPublishingSchedule.backoff(3)).isEqualTo(Duration.ofSeconds(4));
        assertThat(OutboxPublishingSchedule.backoff(5)).isEqualTo(Duration.ofSeconds(16));
        assertThat(OutboxPublishingSchedule.backoff(6)).isEqualTo(Duration.ofSeconds(30));
        assertThat(OutboxPublishingSchedule.backoff(50)).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void aFailedBatchSkipsRunsUntilTheBackoffHasPassed() {
        when(publisher.publishBatch()).thenReturn(FAILED);

        schedule.drain();                  // fails: back off 1s
        clock.advance(Duration.ofMillis(500));
        schedule.drain();                  // skipped
        clock.advance(Duration.ofMillis(600));
        schedule.drain();                  // runs, fails again: back off 2s
        clock.advance(Duration.ofSeconds(1));
        schedule.drain();                  // skipped

        verify(publisher, times(2)).publishBatch();
    }

    @Test
    void aSuccessResetsTheBackoff() {
        when(publisher.publishBatch()).thenReturn(FAILED, EMPTY, FAILED);

        schedule.drain();                  // fails: 1s
        clock.advance(Duration.ofSeconds(2));
        schedule.drain();                  // succeeds: reset
        schedule.drain();                  // runs straight away, fails: back to 1s, not 2s
        clock.advance(Duration.ofMillis(1100));
        schedule.drain();

        verify(publisher, times(4)).publishBatch();
    }

    @Test
    void itKeepsDrainingWhileBatchesComeBackFull() {
        when(publisher.publishBatch()).thenReturn(FULL, FULL, LAST);

        schedule.drain();

        verify(publisher, times(3)).publishBatch();
    }

    /** A clock a test can move forward. */
    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
