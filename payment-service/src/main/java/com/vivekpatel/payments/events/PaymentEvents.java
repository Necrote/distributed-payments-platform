package com.vivekpatel.payments.events;

import java.util.List;

/**
 * Where each {@link PaymentEvent} goes, and under what key.
 *
 * <p>The topic names match the {@code kafka-init} service in {@code docker-compose.yml}, which
 * creates them: auto-creation is off on the broker, so a name here that isn't there fails at the
 * producer instead of quietly creating a topic nobody reads.
 */
public final class PaymentEvents {

    public static final String PAYMENT_CREATED = "payment.created";
    public static final String PAYMENT_AUTHORIZED = "payment.authorized";
    public static final String PAYMENT_CAPTURED = "payment.captured";
    public static final String PAYMENT_FAILED = "payment.failed";
    public static final String PAYMENT_REFUNDED = "payment.refunded";
    /** Published by ledger-service, not by this one; listed so the inventory is in one place. */
    public static final String LEDGER_POSTED = "ledger.posted";

    /** Every topic the platform uses, as created by {@code kafka-init}. */
    public static final List<String> ALL_TOPICS = List.of(
            PAYMENT_CREATED, PAYMENT_AUTHORIZED, PAYMENT_CAPTURED, PAYMENT_FAILED, PAYMENT_REFUNDED, LEDGER_POSTED);

    private PaymentEvents() {
    }

    /**
     * One topic per event type, so a topic's messages all have one shape and a consumer can read
     * it without a type header naming our Java classes.
     *
     * <p>No {@code default}: a new {@link PaymentEvent} that isn't mapped here is a compile error.
     */
    public static String topicOf(PaymentEvent event) {
        return switch (event) {
            case PaymentEvent.PaymentCreated created -> PAYMENT_CREATED;
            case PaymentEvent.PaymentAuthorized authorized -> PAYMENT_AUTHORIZED;
            case PaymentEvent.PaymentCaptured captured -> PAYMENT_CAPTURED;
            case PaymentEvent.PaymentFailed failed -> PAYMENT_FAILED;
            case PaymentEvent.PaymentRefunded refunded -> PAYMENT_REFUNDED;
        };
    }

    /**
     * The payment id. Exactly what that buys, and no more:
     *
     * <ul>
     *   <li><b>Within a partition, order holds.</b> The key picks the partition, so within one
     *       topic, a payment's events are in one partition, in the order they were published.</li>
     *   <li><b>Not across topics.</b> Each event type has its own topic. The same key lands in the
     *       same partition <i>number</i> in each topic (same key, same partition count, same
     *       partitioner), but those are different partitions, and Kafka orders nothing between
     *       them. A consumer of {@code payment.captured} and {@code payment.refunded} can see them
     *       in either order.</li>
     *   <li><b>Not across payments.</b> Different payments land in different partitions, and
     *       nothing is ordered between partitions. Nothing may depend on cross-payment order.</li>
     * </ul>
     *
     * <p>"Kafka preserves order" is false as stated. "Kafka preserves order within a partition,
     * which is why the key is the payment id" is the true sentence.
     */
    public static String keyOf(PaymentEvent event) {
        return event.paymentId().toString();
    }
}
