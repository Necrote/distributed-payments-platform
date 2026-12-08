package com.vivekpatel.payments.publishing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.vivekpatel.payments.events.PaymentEvents;
import com.vivekpatel.payments.processor.FakeProcessor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Phase 4, proven end to end: HTTP in, Kafka out, with nothing called by hand. Payments go through
 * the API, the <i>scheduled</i> publisher drains the outbox exactly as in production (it's off in
 * the test profile and switched on here), and a plain consumer reads the topics the way another
 * service would.
 *
 * <p>Three things this class is for:
 * <ul>
 *   <li><b>Publish:</b> a payment's events arrive on their topics, keyed by payment id, with the
 *       payload that describes it.</li>
 *   <li><b>Redelivery tolerance:</b> a crash between send and mark sends an event again, and the
 *       second copy is the same message - same event id, key and payload - so a consumer can drop
 *       it on the event id.</li>
 *   <li><b>Recovery after an outage:</b> with the broker paused, payments keep succeeding and the
 *       outbox fills; resumed, it drains and nothing is lost.</li>
 * </ul>
 *
 * <p>Kafka tests are the flaky ones, so: every wait is Awaitility polling a condition up to a
 * generous deadline, never a sleep; every consumer starts from {@code earliest} in a fresh group, so
 * a message sent before it subscribed is still seen; and assertions are about <i>these</i> payments'
 * ids, never about how many messages a shared topic holds.
 *
 * <p><b>Teardown order matters here, because a scheduler is running.</b> Spring caches test
 * contexts, so without {@code @DirtiesContext} this one - publisher still polling every 200ms -
 * would outlive its containers and log connection errors for the rest of the build; the first run
 * showed it. And {@code @Testcontainers} is declared <i>before</i> {@code @SpringBootTest} so its
 * extension is registered first and its after-all runs last: the context closes, the schedule
 * stops, and only then do PostgreSQL and Kafka go away.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
class PaymentEventsEndToEndIT {

    private static final Duration GENEROUS = Duration.ofSeconds(90);
    private static final List<String> LIFECYCLE_TOPICS = List.of(
            PaymentEvents.PAYMENT_CREATED, PaymentEvents.PAYMENT_AUTHORIZED, PaymentEvents.PAYMENT_CAPTURED);

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    static FakeProcessor processor = FakeProcessor.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("payments.processor.base-url", processor::baseUrl);
        // The real schedule, not a hand-called batch.
        registry.add("payments.outbox.publisher.enabled", () -> "true");
        registry.add("payments.outbox.publisher.poll-interval-ms", () -> "200");
        // Production's timeouts, scaled down so an outage fails a send in seconds rather than 30.
        // delivery.timeout.ms must stay >= linger.ms + request.timeout.ms.
        registry.add("spring.kafka.producer.properties.request.timeout.ms", () -> "2000");
        registry.add("spring.kafka.producer.properties.delivery.timeout.ms", () -> "4000");
        registry.add("spring.kafka.producer.properties.max.block.ms", () -> "4000");
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MeterRegistry meters;

    private KafkaConsumer<String, String> consumer;
    private final List<ConsumerRecord<String, String>> received = new ArrayList<>();

    @BeforeAll
    static void createTopics() throws Exception {
        try (AdminClient admin = AdminClient.create(
                Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(PaymentEvents.ALL_TOPICS.stream().map(t -> new NewTopic(t, 3, (short) 1)).toList())
                    .all().get(30, TimeUnit.SECONDS);
        }
    }

    @BeforeEach
    void subscribeFromEarliest() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "e2e-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        consumer = new KafkaConsumer<>(props);
        consumer.subscribe(LIFECYCLE_TOPICS);
    }

    @AfterEach
    void closeConsumerAndMakeSureTheBrokerIsRunning() {
        consumer.close();
        // A failed outage test must not leave the broker frozen for the next one.
        if (isPaused()) {
            unpauseBroker();
        }
    }

    @AfterAll
    static void stopProcessor() {
        processor.close();
    }

    @Test
    void aPaymentsLifecycleArrivesOnItsTopicsKeyedByPaymentWithItsPayload() throws Exception {
        String paymentId = createPayment();
        mockMvc.perform(post("/payments/{id}/capture", paymentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CAPTURED"));

        Map<String, ConsumerRecord<String, String>> byTopic = new HashMap<>();
        await().atMost(GENEROUS).pollInSameThread().untilAsserted(() -> {
            for (ConsumerRecord<String, String> r : pollFor(Set.of(paymentId))) {
                byTopic.putIfAbsent(r.topic(), r);
            }
            assertThat(byTopic).containsOnlyKeys(LIFECYCLE_TOPICS);
        });

        for (ConsumerRecord<String, String> r : byTopic.values()) {
            assertThat(r.key()).as("key on %s", r.topic()).isEqualTo(paymentId);
            JsonNode event = objectMapper.readTree(r.value());
            assertThat(event.get("paymentId").asText()).isEqualTo(paymentId);
            assertThat(event.get("merchantId").asText()).isEqualTo("merchant-e2e");
            // The event id is the outbox row's id, and that row is now marked published.
            assertThat(jdbc.queryForObject(
                    "SELECT published_at IS NOT NULL FROM outbox_events WHERE id = ?::uuid",
                    Boolean.class, event.get("eventId").asText())).isTrue();
        }
        JsonNode created = objectMapper.readTree(byTopic.get(PaymentEvents.PAYMENT_CREATED).value());
        assertThat(created.get("amountMinor").asLong()).isEqualTo(12500);
        assertThat(created.get("currency").asText()).isEqualTo("INR");
        JsonNode authorized = objectMapper.readTree(byTopic.get(PaymentEvents.PAYMENT_AUTHORIZED).value());
        assertThat(authorized.get("authorizationId").asText()).isNotBlank();
        JsonNode captured = objectMapper.readTree(byTopic.get(PaymentEvents.PAYMENT_CAPTURED).value());
        assertThat(captured.get("amountMinor").asLong()).isEqualTo(12500);
    }

    /**
     * A crash after the send and before the commit leaves the row unpublished, so it goes again.
     * Setting {@code published_at} back to null is exactly the state that crash leaves behind.
     */
    @Test
    void aCrashBetweenSendAndMarkSendsTheEventAgainAsTheSameMessage() throws Exception {
        String paymentId = createPayment();
        List<ConsumerRecord<String, String>> first = awaitEvents(Set.of(paymentId), 2);
        String createdEventId = eventIdOf(only(first, PaymentEvents.PAYMENT_CREATED));

        int reset = jdbc.update(
                "UPDATE outbox_events SET published_at = NULL WHERE id = ?::uuid", createdEventId);
        assertThat(reset).isOne();

        await().atMost(GENEROUS).pollInSameThread().untilAsserted(() -> {
            pollFor(Set.of(paymentId));
            assertThat(copiesOf(createdEventId)).hasSize(2);
        });
        List<ConsumerRecord<String, String>> copies = copiesOf(createdEventId);
        assertThat(copies.get(1).key()).isEqualTo(copies.get(0).key());
        assertThat(copies.get(1).partition()).as("same key, same partition").isEqualTo(copies.get(0).partition());
        assertThat(objectMapper.readTree(copies.get(1).value()))
                .as("the redelivery is the same message, so the event id is enough to drop it")
                .isEqualTo(objectMapper.readTree(copies.get(0).value()));
        // Three messages, two events: a consumer that dedupes on eventId sees each once.
        List<ConsumerRecord<String, String>> mine =
                received.stream().filter(r -> paymentId.equals(r.key())).toList();
        assertThat(mine).hasSize(3);
        assertThat(eventIds(mine)).hasSize(2);
    }

    @Test
    void withTheBrokerPausedPaymentsKeepSucceedingAndTheBacklogDrainsWhenItReturns() throws Exception {
        // Warm: the producer has its connection and metadata, as a running service would.
        String before = createPayment();
        awaitEvents(Set.of(before), 2);
        double failuresBefore = meters.get("outbox.publish.failures").counter().count();

        pauseBroker();
        Set<String> duringOutage = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            long started = System.nanoTime();
            duringOutage.add(createPayment());
            // No broker on the payment path: the outage costs nothing here.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        }

        // The backlog is visible, and the publisher is trying and failing, not idle.
        assertThat(unpublishedFor(duringOutage)).isEqualTo(20);
        assertThat(meters.get("outbox.unpublished").gauge().value()).isGreaterThanOrEqualTo(20.0);
        // The counter moves before the failed batch commits its attempts, so wait for both.
        await().atMost(GENEROUS).untilAsserted(() -> {
            assertThat(meters.get("outbox.publish.failures").counter().count()).isGreaterThan(failuresBefore);
            assertThat(jdbc.queryForObject(
                    "SELECT coalesce(max(attempts), 0) FROM outbox_events WHERE published_at IS NULL",
                    Integer.class)).isPositive();
        });

        unpauseBroker();

        List<ConsumerRecord<String, String>> drained = awaitEvents(duringOutage, 20);
        await().atMost(GENEROUS).untilAsserted(() -> assertThat(unpublishedFor(duringOutage)).isZero());
        assertThat(eventIds(drained)).as("nothing lost").hasSize(20);
        assertThat(eventIds(drained)).as("exactly the events the outbox holds for them").containsExactlyInAnyOrderElementsOf(
                jdbc.queryForList("SELECT id::text FROM outbox_events WHERE aggregate_id::text = ANY (?)",
                        String.class, (Object) duringOutage.toArray(String[]::new)));
        // A send that timed out while the broker was frozen may still have reached it, and the
        // outbox then sends it again. That's at-least-once; any copy must be the same message.
        Map<String, List<ConsumerRecord<String, String>>> byEvent = new HashMap<>();
        drained.forEach(r -> byEvent.computeIfAbsent(eventIdOf(r), k -> new ArrayList<>()).add(r));
        for (List<ConsumerRecord<String, String>> copies : byEvent.values()) {
            for (ConsumerRecord<String, String> copy : copies) {
                assertThat(copy.key()).isEqualTo(copies.get(0).key());
                assertThat(copy.value()).isEqualTo(copies.get(0).value());
            }
        }
        System.out.printf("Outage drain: %d messages for %d events%n", drained.size(), byEvent.size());
    }

    // --- helpers -----------------------------------------------------------------------------

    private String createPayment() throws Exception {
        String body = """
                {"merchantId":"merchant-e2e","amount":12500,"currency":"INR","paymentMethodToken":"tok_test_123"}
                """;
        String response = mockMvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("AUTHORIZED"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.id");
    }

    /** Polls once, keeps everything, and returns what belongs to these payments. */
    private List<ConsumerRecord<String, String>> pollFor(Set<String> paymentIds) {
        consumer.poll(Duration.ofMillis(500)).forEach(received::add);
        return received.stream().filter(r -> paymentIds.contains(r.key())).toList();
    }

    /** Waits until these payments have at least {@code distinctEvents} distinct events in Kafka. */
    private List<ConsumerRecord<String, String>> awaitEvents(Set<String> paymentIds, int distinctEvents) {
        List<ConsumerRecord<String, String>> mine = new ArrayList<>();
        await().atMost(GENEROUS).pollInSameThread().untilAsserted(() -> {
            mine.clear();
            mine.addAll(pollFor(paymentIds));
            assertThat(eventIds(mine)).hasSizeGreaterThanOrEqualTo(distinctEvents);
        });
        return mine;
    }

    private List<ConsumerRecord<String, String>> copiesOf(String eventId) {
        return received.stream().filter(r -> eventId.equals(eventIdOf(r))).toList();
    }

    private Set<String> eventIds(Collection<ConsumerRecord<String, String>> records) {
        Set<String> ids = new HashSet<>();
        records.forEach(r -> ids.add(eventIdOf(r)));
        return ids;
    }

    private static ConsumerRecord<String, String> only(List<ConsumerRecord<String, String>> records, String topic) {
        List<ConsumerRecord<String, String>> onTopic = records.stream().filter(r -> r.topic().equals(topic)).toList();
        assertThat(onTopic).hasSize(1);
        return onTopic.get(0);
    }

    private String eventIdOf(ConsumerRecord<String, String> r) {
        try {
            return objectMapper.readTree(r.value()).get("eventId").asText();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private long unpublishedFor(Set<String> paymentIds) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE published_at IS NULL AND aggregate_id::text = ANY (?)",
                Long.class, (Object) paymentIds.toArray(String[]::new));
    }

    /** docker pause: the broker freezes with its connections open, the nastiest kind of down. */
    private static void pauseBroker() {
        DockerClientFactory.instance().client().pauseContainerCmd(kafka.getContainerId()).exec();
    }

    private static void unpauseBroker() {
        DockerClientFactory.instance().client().unpauseContainerCmd(kafka.getContainerId()).exec();
    }

    private static boolean isPaused() {
        Boolean paused = DockerClientFactory.instance().client()
                .inspectContainerCmd(kafka.getContainerId()).exec().getState().getPaused();
        return Boolean.TRUE.equals(paused);
    }
}
