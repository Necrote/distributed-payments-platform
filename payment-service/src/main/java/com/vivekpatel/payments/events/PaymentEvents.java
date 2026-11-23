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
     * The payment id: Kafka orders messages only within a partition, and the key picks the
     * partition, so all of one payment's events stay in order. Order across payments is not
     * guaranteed, and nothing may depend on it.
     */
    public static String keyOf(PaymentEvent event) {
        return event.paymentId().toString();
    }
}
