package com.vivekpatel.payments.publishing;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vivekpatel.payments.events.PaymentEvent;
import com.vivekpatel.payments.events.PaymentEvents;
import com.vivekpatel.payments.outbox.Outbox;
import com.vivekpatel.payments.outbox.OutboxEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.utils.Utils;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The publisher against real PostgreSQL and a real broker. The scheduled drain is off in the test
 * profile; these call {@link OutboxPublisher#publishBatch()} directly, from one thread or two -
 * two threads in one JVM take separate connections and separate transactions, which is exactly how
 * two instances meet at the database.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class OutboxPublisherIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        // A send to a missing topic waits this long for metadata; 2s keeps the failure test quick.
        registry.add("spring.kafka.producer.properties.max.block.ms", () -> "2000");
    }

    @Autowired
    OutboxPublisher publisher;

    @Autowired
    Outbox outbox;

    @Autowired
    OutboxEventRepository rows;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MeterRegistry meters;

    @BeforeAll
    static void createTopics() throws Exception {
        try (AdminClient admin = AdminClient.create(
                Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(PaymentEvents.ALL_TOPICS.stream().map(t -> new NewTopic(t, 3, (short) 1)).toList())
                    .all().get(30, TimeUnit.SECONDS);
        }
    }

    @BeforeEach
    void emptyOutbox() {
        jdbc.update("DELETE FROM outbox_events");
    }

    @Test
    void publishesEachRowToItsTopicKeyedByPaymentAndMarksItPublished() throws Exception {
        List<PaymentEvent> events = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            events.add(record(created(UUID.randomUUID())));
        }

        OutboxPublisher.BatchResult result = publisher.publishBatch();

        assertThat(result.published()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class))
                .isZero();
        Map<String, ConsumerRecord<String, String>> byEventId = consumeAll(PaymentEvents.PAYMENT_CREATED);
        for (PaymentEvent sent : events) {
            ConsumerRecord<String, String> received = byEventId.get(sent.eventId().toString());
            assertThat(received).as("event %s reached Kafka", sent.eventId()).isNotNull();
            assertThat(received.key()).isEqualTo(sent.paymentId().toString());
            assertThat(objectMapper.readValue(received.value(), PaymentEvent.PaymentCreated.class)).isEqualTo(sent);
        }
    }

    /**
     * The partition assignment, pinned. Within each topic one payment's events share a partition,
     * picked by Kafka's default partitioner from the key: murmur2(key bytes) mod partition count.
     * Same key and same count in every topic means the same partition number in each - but they
     * are three different partitions, and nothing orders one against another.
     */
    @Test
    void aPaymentsEventsShareAPartitionNumberInEveryTopicPickedByItsKey() throws Exception {
        UUID payment = UUID.randomUUID();
        PaymentEvent createdEvent = record(created(payment));
        Thread.sleep(5);
        PaymentEvent authorizedEvent = record(new PaymentEvent.PaymentAuthorized(
                UUID.randomUUID(), payment, Instant.now(), "m-1", 12500, "INR", "auth_1"));
        Thread.sleep(5);
        PaymentEvent capturedEvent = record(new PaymentEvent.PaymentCaptured(
                UUID.randomUUID(), payment, Instant.now(), "m-1", 12500, "INR"));
        while (publisher.publishBatch().published() > 0) {
            // the ordering rule frees one event per payment per batch
        }

        int expected = Utils.toPositive(Utils.murmur2(payment.toString().getBytes(StandardCharsets.UTF_8))) % 3;
        assertThat(consumeAll(PaymentEvents.PAYMENT_CREATED).get(createdEvent.eventId().toString()).partition())
                .isEqualTo(expected);
        assertThat(consumeAll(PaymentEvents.PAYMENT_AUTHORIZED).get(authorizedEvent.eventId().toString()).partition())
                .isEqualTo(expected);
        assertThat(consumeAll(PaymentEvents.PAYMENT_CAPTURED).get(capturedEvent.eventId().toString()).partition())
                .isEqualTo(expected);
    }

    @Test
    void differentPaymentsSpreadAcrossPartitionsSoNothingOrdersThemAgainstEachOther() {
        for (int i = 0; i < 30; i++) {
            record(created(UUID.randomUUID()));
        }
        publisher.publishBatch();

        Map<Integer, Long> perPartition = new HashMap<>();
        for (ConsumerRecord<String, String> r : consumeAllRecords(PaymentEvents.PAYMENT_CREATED)) {
            int expected = Utils.toPositive(Utils.murmur2(r.key().getBytes(StandardCharsets.UTF_8))) % 3;
            assertThat(r.partition()).as("partition of key %s", r.key()).isEqualTo(expected);
            perPartition.merge(r.partition(), 1L, Long::sum);
        }
        assertThat(perPartition.keySet()).containsExactlyInAnyOrder(0, 1, 2);
    }

    @Test
    void theProducersOwnMetricsShowSendsAndNoRecordErrors() {
        // Prime the producer so its metrics exist, then measure the change: the producer is shared
        // by the whole Spring context, and the poison-row test's sends to a missing topic are real
        // record errors. The counter is cumulative, so "zero" means "this traffic added none".
        record(created(UUID.randomUUID()));
        publisher.publishBatch();
        double sendsBefore = total("kafka.producer.record.send.total");
        double errorsBefore = total("kafka.producer.record.error.total");

        for (int i = 0; i < 5; i++) {
            record(created(UUID.randomUUID()));
        }
        assertThat(publisher.publishBatch().published()).isEqualTo(5);

        // Bound by Spring Boot from the Kafka client's own metrics; on /actuator/prometheus as
        // kafka_producer_record_send_total and kafka_producer_record_error_total.
        assertThat(total("kafka.producer.record.send.total") - sendsBefore).isEqualTo(5.0);
        assertThat(total("kafka.producer.record.error.total") - errorsBefore).isZero();
    }

    private double total(String meterName) {
        List<io.micrometer.core.instrument.Meter> found = meters.find(meterName).meters().stream().toList();
        assertThat(found).as("meter %s is registered", meterName).isNotEmpty();
        double sum = 0;
        for (io.micrometer.core.instrument.Meter meter : found) {
            for (io.micrometer.core.instrument.Measurement m : meter.measure()) {
                sum += m.getValue();
            }
        }
        return sum;
    }

    @Test
    void onePaymentsEventsArePublishedInTheOrderTheyHappened() throws Exception {
        UUID payment = UUID.randomUUID();
        PaymentEvent createdEvent = record(created(payment));
        Thread.sleep(5);
        PaymentEvent authorizedEvent = record(new PaymentEvent.PaymentAuthorized(
                UUID.randomUUID(), payment, Instant.now(), "m-1", 12500, "INR", "auth_1"));
        Thread.sleep(5);
        PaymentEvent capturedEvent = record(new PaymentEvent.PaymentCaptured(
                UUID.randomUUID(), payment, Instant.now(), "m-1", 12500, "INR"));

        // Only the earliest is eligible while it's unpublished; each batch frees the next.
        assertThat(publisher.publishBatch().published()).isEqualTo(1);
        assertThat(publisher.publishBatch().published()).isEqualTo(1);
        assertThat(publisher.publishBatch().published()).isEqualTo(1);
        assertThat(publisher.publishBatch().published()).isZero();

        long createdAt = consumeAll(PaymentEvents.PAYMENT_CREATED).get(createdEvent.eventId().toString()).timestamp();
        long authorizedAt =
                consumeAll(PaymentEvents.PAYMENT_AUTHORIZED).get(authorizedEvent.eventId().toString()).timestamp();
        long capturedAt =
                consumeAll(PaymentEvents.PAYMENT_CAPTURED).get(capturedEvent.eventId().toString()).timestamp();
        assertThat(createdAt).isLessThanOrEqualTo(authorizedAt);
        assertThat(authorizedAt).isLessThanOrEqualTo(capturedAt);
    }

    @Test
    void twoInstancesDrainTogetherAndNeverPublishTheSameRowTwice() throws Exception {
        int total = 300;
        for (int i = 0; i < total; i++) {
            record(created(UUID.randomUUID()));
        }

        AtomicInteger byA = new AtomicInteger();
        AtomicInteger byB = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> drain(start, byA));
        CompletableFuture<Void> b = CompletableFuture.runAsync(() -> drain(start, byB));
        start.countDown();
        CompletableFuture.allOf(a, b).get(60, TimeUnit.SECONDS);

        assertThat(byA.get() + byB.get()).isEqualTo(total);
        assertThat(byA.get()).as("instance A published some").isPositive();
        assertThat(byB.get()).as("instance B published some").isPositive();
        List<ConsumerRecord<String, String>> messages = consumeAllRecords(PaymentEvents.PAYMENT_CREATED);
        assertThat(messages).hasSize(total);
        assertThat(messages.stream().map(r -> eventIdOf(r.value())).distinct().count())
                .as("no event published twice").isEqualTo(total);
    }

    @Test
    void rowsLockedByAnotherInstanceAreSkippedNotWaitedFor() throws Exception {
        for (int i = 0; i < 30; i++) {
            record(created(UUID.randomUUID()));
        }
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // "Instance A": locks the first 10 and sits on them, as if mid-publish.
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            assertThat(rows.lockNextBatch(10)).hasSize(10);
            locked.countDown();
            await(release);
            status.setRollbackOnly();
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        OutboxPublisher.BatchResult result = publisher.publishBatch();

        // "Instance B" didn't wait for A's locks, and took only what A doesn't hold.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(result.published()).isEqualTo(20);
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        // A let go without publishing; its 10 are still waiting, and now B can take them.
        assertThat(publisher.publishBatch().published()).isEqualTo(10);
    }

    @Test
    void aRowThatCanNeverBeSentRecordsItsFailureAndDoesNotStallTheRest() throws Exception {
        UUID poison = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, created_at)
                VALUES (?, 'PAYMENT', ?, 'payment.no-such-topic', '{"x":1}'::jsonb, now() - interval '1 minute')
                """, poison, UUID.randomUUID());
        for (int i = 0; i < 3; i++) {
            record(created(UUID.randomUUID()));
        }

        // First batch: the poison row is oldest; it fails and stops the batch, as any failure does.
        OutboxPublisher.BatchResult first = publisher.publishBatch();
        assertThat(first.failed()).isOne();
        assertThat(first.stoppedOnFailure()).isTrue();
        Map<String, Object> failedRow = jdbc.queryForMap(
                "SELECT attempts, last_error, published_at FROM outbox_events WHERE id = ?", poison);
        assertThat(failedRow).containsEntry("attempts", 1).containsEntry("published_at", null);
        assertThat((String) failedRow.get("last_error")).contains("not present in metadata");

        // Next batch: it has failed before, so it goes to the back, and the rest get through.
        OutboxPublisher.BatchResult second = publisher.publishBatch();
        assertThat(second.published()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, poison))
                .isEqualTo(2);
    }

    @Test
    void depthIsVisibleAsAMetricAndFallsAsTheOutboxDrains() {
        for (int i = 0; i < 4; i++) {
            record(created(UUID.randomUUID()));
        }
        assertThat(meters.get("outbox.unpublished").gauge().value()).isEqualTo(4.0);
        assertThat(meters.get("outbox.oldest.unpublished.age").gauge().value()).isGreaterThanOrEqualTo(0.0);

        publisher.publishBatch();

        assertThat(meters.get("outbox.unpublished").gauge().value()).isZero();
        assertThat(meters.get("outbox.oldest.unpublished.age").gauge().value()).isZero();
    }

    private void drain(CountDownLatch start, AtomicInteger published) {
        await(start);
        int idleRounds = 0;
        while (idleRounds < 3) {
            int n = publisher.publishBatch().published();
            published.addAndGet(n);
            idleRounds = n == 0 ? idleRounds + 1 : 0;
        }
    }

    private PaymentEvent record(PaymentEvent event) {
        tx.executeWithoutResult(status -> outbox.record(event));
        return event;
    }

    private static PaymentEvent.PaymentCreated created(UUID paymentId) {
        return new PaymentEvent.PaymentCreated(UUID.randomUUID(), paymentId, Instant.now(), "m-1", 12500, "INR");
    }

    private String eventIdOf(String json) {
        try {
            return objectMapper.readTree(json).get("eventId").asText();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private Map<String, ConsumerRecord<String, String>> consumeAll(String topic) {
        Map<String, ConsumerRecord<String, String>> byEventId = new HashMap<>();
        for (ConsumerRecord<String, String> r : consumeAllRecords(topic)) {
            byEventId.put(eventIdOf(r.value()), r);
        }
        return byEventId;
    }

    /** Everything on the topic, read until it goes quiet. */
    private static List<ConsumerRecord<String, String>> consumeAllRecords(String topic) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        List<ConsumerRecord<String, String>> all = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            long quietSince = System.nanoTime();
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline) {
                var batch = consumer.poll(Duration.ofMillis(300));
                batch.forEach(all::add);
                if (!batch.isEmpty()) {
                    quietSince = System.nanoTime();
                } else if (!all.isEmpty() && System.nanoTime() - quietSince > Duration.ofSeconds(2).toNanos()) {
                    break;
                }
            }
        }
        return all;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch never opened");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
