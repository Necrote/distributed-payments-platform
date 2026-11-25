package com.vivekpatel.payments.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.vivekpatel.payments.events.PaymentEvent;
import com.vivekpatel.payments.processor.FakeProcessor;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.IllegalTransactionStateException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Today's "done": with the broker down, payments still succeed, and their events accumulate in
 * {@code outbox_events}, unpublished.
 *
 * <p>"Down" is as down as it gets: {@code spring.kafka.bootstrap-servers} points at a port nothing
 * listens on. If anything on the payment path tried to reach Kafka, a create would wait out
 * {@code max.block.ms} (10s) and fail. Instead it returns in well under that.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class OutboxIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static FakeProcessor processor = FakeProcessor.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("payments.processor.base-url", processor::baseUrl);
        int nothingListens;
        try (ServerSocket socket = new ServerSocket(0)) {
            nothingListens = socket.getLocalPort();
        }
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:" + nothingListens);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Outbox outbox;

    @Autowired
    ObjectMapper objectMapper;

    @AfterEach
    void reset() {
        processor.approveAll();
    }

    @AfterAll
    static void stopProcessor() {
        processor.close();
    }

    @Test
    void withTheBrokerDownAPaymentSucceedsAndItsEventsWaitUnpublished() throws Exception {
        long started = System.nanoTime();
        UUID id = createPayment(201, "AUTHORIZED");
        // Nothing waited for a broker: a Kafka call would have blocked for max.block.ms (10s).
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));

        List<Map<String, Object>> rows = rowsFor(id);
        assertThat(rows).extracting(r -> r.get("event_type"))
                .containsExactly("payment.created", "payment.authorized");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("published_at")).as("unpublished").isNull();
            assertThat(row.get("attempts")).isEqualTo(0);
            assertThat(row.get("aggregate_type")).isEqualTo("PAYMENT");
            assertThat(row.get("aggregate_id")).isEqualTo(id);
        });
    }

    @Test
    void thePayloadIsTheEventItselfAndItsIdIsTheRowsId() throws Exception {
        UUID id = createPayment(201, "AUTHORIZED");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT id, payload::text AS payload FROM outbox_events "
                        + "WHERE aggregate_id = ? AND event_type = 'payment.authorized'", id);
        PaymentEvent.PaymentAuthorized event =
                objectMapper.readValue((String) row.get("payload"), PaymentEvent.PaymentAuthorized.class);

        // The row id is the event id: what a consumer will deduplicate on, from end to end.
        assertThat(event.eventId()).isEqualTo(row.get("id"));
        assertThat(event.paymentId()).isEqualTo(id);
        assertThat(event.authorizationId()).startsWith("auth_");
        assertThat((String) row.get("payload")).doesNotContainIgnoringCase("token");
    }

    @Test
    void aDeclineRecordsPaymentFailedWithItsReason() throws Exception {
        processor.declineAll("INSUFFICIENT_FUNDS");

        UUID id = createPayment(201, "FAILED");

        assertThat(rowsFor(id)).extracting(r -> r.get("event_type"))
                .containsExactly("payment.created", "payment.failed");
        assertThat(jdbc.queryForObject(
                        "SELECT payload ->> 'reason' FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.failed'",
                        String.class, id))
                .isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void anUnknownOutcomeRecordsOnlyTheCreation() throws Exception {
        // Past the test profile's 1s read timeout: we don't know, so we publish nothing about it.
        processor.approveAfter(Duration.ofSeconds(3));

        String body = mockMvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body()))
                .andExpect(status().isGatewayTimeout())
                .andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(JsonPath.read(body, "$.paymentId"));

        assertThat(rowsFor(id)).extracting(r -> r.get("event_type")).containsExactly("payment.created");
    }

    @Test
    void aCaptureAddsPaymentCaptured() throws Exception {
        UUID id = createPayment(201, "AUTHORIZED");

        mockMvc.perform(post("/payments/{id}/capture", id)).andExpect(status().isOk());

        assertThat(rowsFor(id)).extracting(r -> r.get("event_type"))
                .containsExactly("payment.created", "payment.authorized", "payment.captured");
    }

    @Test
    void theOutboxAccumulatesWhileNothingPublishes() throws Exception {
        long before = jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class);

        for (int i = 0; i < 5; i++) {
            createPayment(201, "AUTHORIZED");
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class))
                .isEqualTo(before + 10);
    }

    @Test
    void aReplayRecordsNothing() throws Exception {
        String key = "key-" + UUID.randomUUID();
        String first = mockMvc.perform(post("/payments").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(JsonPath.read(first, "$.id"));

        mockMvc.perform(post("/payments").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body()))
                .andExpect(status().isOk());

        assertThat(rowsFor(id)).hasSize(2);
    }

    @Test
    void anEventCannotBeRecordedOutsideATransaction() {
        // An event in a transaction of its own would be the two-commit problem again.
        PaymentEvent event = new PaymentEvent.PaymentCreated(
                UUID.randomUUID(), UUID.randomUUID(), Instant.now(), "m-1", 100, "INR");

        assertThatThrownBy(() -> outbox.record(event)).isInstanceOf(IllegalTransactionStateException.class);
    }

    private UUID createPayment(int expectedStatus, String paymentStatus) throws Exception {
        String body = mockMvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body()))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.status").value(paymentStatus))
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(body, "$.id"));
    }

    private List<Map<String, Object>> rowsFor(UUID paymentId) {
        return jdbc.queryForList(
                "SELECT event_type, published_at, attempts, aggregate_type, aggregate_id FROM outbox_events "
                        + "WHERE aggregate_id = ? ORDER BY created_at, event_type DESC",
                paymentId);
    }

    private static String body() {
        return """
                {"merchantId":"merchant-outbox","amount":12500,"currency":"INR","paymentMethodToken":"tok_test_123"}""";
    }
}
