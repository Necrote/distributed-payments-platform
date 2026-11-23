package com.vivekpatel.payments.events;

import java.time.Instant;
import java.util.UUID;

/**
 * Something that happened to a payment, published for other services. The event contract.
 *
 * <p><b>Sealed, so every consumer of this type is checked by the compiler.</b> A {@code switch} over
 * a {@code PaymentEvent} with no {@code default} must handle every record listed in {@code permits};
 * add a new event and every such switch stops compiling until it decides what to do with it. A new
 * event type cannot be silently unhandled - which is the failure that matters with events, because
 * nothing errors when a message is ignored. {@link PaymentEvents#topicOf} is the first such switch.
 *
 * <p>Every event carries:
 * <ul>
 *   <li>{@code eventId} - unique per event. Consumers record it to deduplicate, because Kafka
 *       delivers at least once (Phase 4, {@code processed_events}).</li>
 *   <li>{@code paymentId} - also the Kafka key, so one payment's events land on one partition and
 *       stay in order.</li>
 *   <li>{@code occurredAt} - when it happened, not when it was published. Those differ, and with an
 *       outbox they can differ by minutes.</li>
 * </ul>
 *
 * <p>Amounts are minor units with a currency code, as everywhere else in this project. No event
 * carries the card token: events go to other services and their logs, and a token is not theirs.
 */
public sealed interface PaymentEvent
        permits PaymentEvent.PaymentCreated,
                PaymentEvent.PaymentAuthorized,
                PaymentEvent.PaymentCaptured,
                PaymentEvent.PaymentFailed,
                PaymentEvent.PaymentRefunded {

    UUID eventId();

    UUID paymentId();

    Instant occurredAt();

    /** The payment exists and nothing has been asked of the processor yet. */
    record PaymentCreated(
            UUID eventId, UUID paymentId, Instant occurredAt, String merchantId, long amountMinor, String currency)
            implements PaymentEvent {
        public PaymentCreated {
            Checks.common(eventId, paymentId, occurredAt);
            Checks.money(merchantId, amountMinor, currency);
        }
    }

    /** The processor reserved the funds. No money has moved yet. */
    record PaymentAuthorized(
            UUID eventId,
            UUID paymentId,
            Instant occurredAt,
            String merchantId,
            long amountMinor,
            String currency,
            String authorizationId)
            implements PaymentEvent {
        public PaymentAuthorized {
            Checks.common(eventId, paymentId, occurredAt);
            Checks.money(merchantId, amountMinor, currency);
            Checks.present(authorizationId, "authorizationId");
        }
    }

    /** Funds captured: the first event that is a real money movement, and the ledger's trigger. */
    record PaymentCaptured(
            UUID eventId, UUID paymentId, Instant occurredAt, String merchantId, long amountMinor, String currency)
            implements PaymentEvent {
        public PaymentCaptured {
            Checks.common(eventId, paymentId, occurredAt);
            Checks.money(merchantId, amountMinor, currency);
        }
    }

    /**
     * The payment ended without money moving: declined, refused, or voided. {@code reason} is the
     * decline or error code. A payment whose outcome is unknown is not failed, and gets no event.
     */
    record PaymentFailed(UUID eventId, UUID paymentId, Instant occurredAt, String merchantId, String reason)
            implements PaymentEvent {
        public PaymentFailed {
            Checks.common(eventId, paymentId, occurredAt);
            Checks.present(merchantId, "merchantId");
            Checks.present(reason, "reason");
        }
    }

    /** A full refund confirmed by the processor. The ledger posts the mirror image of the capture. */
    record PaymentRefunded(
            UUID eventId, UUID paymentId, Instant occurredAt, String merchantId, long amountMinor, String currency)
            implements PaymentEvent {
        public PaymentRefunded {
            Checks.common(eventId, paymentId, occurredAt);
            Checks.money(merchantId, amountMinor, currency);
        }
    }

    /** Shared validation: an event that leaves this service malformed can't be taken back. */
    final class Checks {
        private Checks() {
        }

        static void common(UUID eventId, UUID paymentId, Instant occurredAt) {
            if (eventId == null || paymentId == null || occurredAt == null) {
                throw new IllegalArgumentException("eventId, paymentId and occurredAt are required");
            }
        }

        static void money(String merchantId, long amountMinor, String currency) {
            present(merchantId, "merchantId");
            if (amountMinor <= 0) {
                throw new IllegalArgumentException("amountMinor must be positive, was " + amountMinor);
            }
            if (currency == null || !currency.matches("[A-Z]{3}")) {
                throw new IllegalArgumentException("currency must be a 3-letter ISO-4217 code");
            }
        }

        static void present(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " is required");
            }
        }
    }
}
