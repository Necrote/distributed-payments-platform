package com.vivekpatel.payments.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.vivekpatel.payments.domain.Payment;
import com.vivekpatel.payments.service.PaymentApplicationService;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The outbox's whole point, enforced on the compiled code: nothing on the payment path may talk to
 * the broker, directly or "just after the commit".
 *
 * <p>Reads the class files of the {@code domain}, {@code service}, {@code persistence} and
 * {@code outbox} packages and fails if any refers to spring-kafka or the Kafka client, or to the
 * after-commit hooks a well-meaning change would reach for: {@code @TransactionalEventListener} and
 * {@code TransactionSynchronization}. Any of them puts a second commit back next to the first, and a
 * crash between the two loses the event again.
 *
 * <p>A class's references to other classes are stored as names in its constant pool, so finding
 * {@code org/springframework/kafka} in the bytes is enough to know it's used. Crude, but with no
 * dependency on an architecture-testing library, and it fails for exactly the change it exists for.
 */
class NoBrokerOnThePaymentPathTest {

    private static final List<String> FORBIDDEN = List.of(
            "org/springframework/kafka",
            "org/apache/kafka",
            "org/springframework/transaction/event",          // @TransactionalEventListener
            "org/springframework/transaction/support/TransactionSynchronization");

    @Test
    void noClassOnThePaymentPathReferencesTheBrokerOrAnAfterCommitHook() throws Exception {
        List<Path> classes = new ArrayList<>();
        for (Class<?> anchor : List.of(Payment.class, PaymentApplicationService.class,
                com.vivekpatel.payments.persistence.PaymentRepository.class, Outbox.class)) {
            classes.addAll(classFilesBeside(anchor));
        }
        // Guard against the scan quietly finding nothing and passing.
        assertThat(classes).extracting(p -> p.getFileName().toString())
                .contains("PaymentApplicationService.class", "Outbox.class", "IdempotentPaymentCreator.class");

        List<String> offenders = new ArrayList<>();
        for (Path file : classes) {
            String constants = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
            for (String forbidden : FORBIDDEN) {
                if (constants.contains(forbidden)) {
                    offenders.add(file.getFileName() + " -> " + forbidden);
                }
            }
        }
        assertThat(offenders).as("the payment path must not depend on the broker").isEmpty();
    }

    @Test
    void theScanWouldCatchAClassThatDidUseKafka() throws IOException {
        // The test's own check, pointed at a class that certainly references spring-kafka.
        try (InputStream in = getClass().getResourceAsStream(
                "/com/vivekpatel/payments/config/KafkaProducerConfig.class")) {
            assertThat(in).isNotNull();
            String constants = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(constants).contains("org/springframework/kafka");
        }
    }

    private static List<Path> classFilesBeside(Class<?> anchor) throws URISyntaxException, IOException {
        URL url = anchor.getResource(anchor.getSimpleName() + ".class");
        Path dir = Path.of(url.toURI()).getParent();
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".class")).toList();
        }
    }
}
