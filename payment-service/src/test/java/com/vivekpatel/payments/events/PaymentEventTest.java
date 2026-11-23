package com.vivekpatel.payments.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class PaymentEventTest {

    private static final UUID PAYMENT = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-11-19T10:15:30.123456Z");

    // Configured like Spring Boot's: modules found, dates as ISO text, not numbers.
    private static final JsonMapper JSON = JsonMapper.builder()
            .findAndAddModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    static List<PaymentEvent> oneOfEach() {
        return List.of(
                new PaymentEvent.PaymentCreated(UUID.randomUUID(), PAYMENT, AT, "m-1", 12500, "INR"),
                new PaymentEvent.PaymentAuthorized(UUID.randomUUID(), PAYMENT, AT, "m-1", 12500, "INR", "auth_1"),
                new PaymentEvent.PaymentCaptured(UUID.randomUUID(), PAYMENT, AT, "m-1", 12500, "INR"),
                new PaymentEvent.PaymentFailed(UUID.randomUUID(), PAYMENT, AT, "m-1", "INSUFFICIENT_FUNDS"),
                new PaymentEvent.PaymentRefunded(UUID.randomUUID(), PAYMENT, AT, "m-1", 12500, "INR"));
    }

    @Test
    void everyEventTypeHasItsOwnTopicAndEveryTopicIsCreated() {
        // oneOfEach() must cover every permitted subtype, or this proves less than it claims.
        assertThat(oneOfEach()).extracting(Object::getClass).map(Class::getSimpleName)
                .containsExactlyInAnyOrderElementsOf(
                        List.of(PaymentEvent.class.getPermittedSubclasses()).stream().map(Class::getSimpleName).toList());

        List<String> topics = oneOfEach().stream().map(PaymentEvents::topicOf).toList();

        assertThat(topics).doesNotHaveDuplicates();
        assertThat(PaymentEvents.ALL_TOPICS).containsAll(topics);
        assertThat(topics).containsExactly(
                "payment.created", "payment.authorized", "payment.captured", "payment.failed", "payment.refunded");
    }

    @Test
    void theKeyIsThePaymentSoOnePaymentsEventsStayInOrder() {
        assertThat(oneOfEach()).extracting(PaymentEvents::keyOf).containsOnly(PAYMENT.toString());
    }

    @ParameterizedTest
    @MethodSource("oneOfEach")
    void eachEventSurvivesAJsonRoundTripUnchanged(PaymentEvent event) throws Exception {
        String json = JSON.writeValueAsString(event);

        assertThat(JSON.readValue(json, event.getClass())).isEqualTo(event);
        // A contract other services read: an ISO timestamp, no Java class names, no card token.
        assertThat(json).contains("\"occurredAt\":\"2026-11-19T10:15:30.123456Z\"")
                .doesNotContain("com.vivekpatel")
                .doesNotContainIgnoringCase("token");
    }

    @Test
    void anEventIsValidatedBeforeItCanLeaveTheService() {
        assertThatThrownBy(() -> new PaymentEvent.PaymentCaptured(null, PAYMENT, AT, "m-1", 12500, "INR"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentEvent.PaymentCaptured(UUID.randomUUID(), PAYMENT, AT, "m-1", 0, "INR"))
                .hasMessageContaining("amountMinor");
        assertThatThrownBy(() -> new PaymentEvent.PaymentCaptured(UUID.randomUUID(), PAYMENT, AT, "m-1", 1, "inr"))
                .hasMessageContaining("currency");
        assertThatThrownBy(() -> new PaymentEvent.PaymentAuthorized(UUID.randomUUID(), PAYMENT, AT, "m-1", 1, "INR", " "))
                .hasMessageContaining("authorizationId");
        assertThatThrownBy(() -> new PaymentEvent.PaymentFailed(UUID.randomUUID(), PAYMENT, AT, "", "X"))
                .hasMessageContaining("merchantId");
        assertThatThrownBy(() -> new PaymentEvent.PaymentFailed(UUID.randomUUID(), PAYMENT, AT, "m-1", null))
                .hasMessageContaining("reason");
    }
}
