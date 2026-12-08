package com.vivekpatel.payments.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vivekpatel.payments.events.PaymentEvent;
import com.vivekpatel.payments.events.PaymentEvents;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records an event to be published, as a row in {@code outbox_events}, inside the caller's
 * transaction. That is the whole of the transactional outbox on the writing side.
 *
 * <p><b>The problem it solves.</b> "Commit the payment, then send to Kafka" is two systems and two
 * commits. If the send fails after the commit, the database says the payment was captured and
 * nothing downstream ever hears it - the ledger never posts, and nothing errors. Sending first is
 * worse: the event goes out and then the commit fails, and the ledger posts money for a capture that
 * never happened. There is no order of the two that is safe.
 *
 * <p>Writing the event as a row in the same transaction as the state change makes it one commit:
 * both facts exist, or neither does. Publishing becomes a separate job - reading unpublished rows
 * and sending them - that can fail and retry without touching the payment.
 *
 * <p><b>Two guards, because the mistake is easy to make:</b>
 * <ul>
 *   <li>{@link Propagation#MANDATORY}: called outside a transaction, this throws. An event recorded
 *       in its own transaction would bring the two-commit problem straight back.</li>
 *   <li>No Kafka here, and none on the payment path. Not {@code kafkaTemplate.send()}, and not
 *       "just after the commit" through an event listener or a transaction synchronization either -
 *       that is still two commits, and a crash between them still loses the event.
 *       {@code NoBrokerOnThePaymentPathTest} fails the build if one appears.</li>
 * </ul>
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class Outbox {

    static final String PAYMENT_AGGREGATE = "PAYMENT";

    private final OutboxEventRepository rows;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public Outbox(OutboxEventRepository rows, ObjectMapper objectMapper, Clock clock) {
        this.rows = rows;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * Adds the event to the caller's transaction. It becomes visible, and publishable, only if that
     * transaction commits; if it rolls back, the event never existed.
     *
     * <p>The payload is serialised now, with the same {@link ObjectMapper} the Kafka producer uses,
     * so what is stored is the document that will be sent - the same JSON, though {@code JSONB}
     * stores it with its keys reordered.
     */
    public void record(PaymentEvent event) {
        rows.save(OutboxEvent.unpublished(
                event.eventId(),
                PAYMENT_AGGREGATE,
                event.paymentId(),
                PaymentEvents.topicOf(event),
                toJson(event),
                Instant.now(clock).truncatedTo(ChronoUnit.MICROS)));
    }

    private String toJson(PaymentEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Event could not be serialised: " + event.getClass().getSimpleName(), e);
        }
    }
}
