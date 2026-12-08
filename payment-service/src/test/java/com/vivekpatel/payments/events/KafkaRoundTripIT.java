package com.vivekpatel.payments.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vivekpatel.payments.config.KafkaProducerConfig;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Today's "done": a message round-trips through a real broker. Produced with the application's
 * own producer configuration ({@code application.yml} plus {@link KafkaProducerConfig}), consumed by
 * a hand-rolled {@link KafkaConsumer} that knows nothing about Spring or our classes - the way
 * another service would read it.
 *
 * <p>The broker is the same {@code apache/kafka} image as docker-compose, with auto-creation off,
 * and the topics are created from {@link PaymentEvents#ALL_TOPICS} - the same list
 * {@code kafka-init} creates. No database: only the Kafka slice of the application is started.
 */
@SpringBootTest(classes = KafkaProducerConfig.class)
@ImportAutoConfiguration({KafkaAutoConfiguration.class, JacksonAutoConfiguration.class})
@Testcontainers
class KafkaRoundTripIT {

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @Autowired
    KafkaTemplate<String, Object> template;

    @Autowired
    ProducerFactory<String, Object> producerFactory;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeAll
    static void createTopics() throws Exception {
        try (AdminClient admin = AdminClient.create(
                Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(PaymentEvents.ALL_TOPICS.stream()
                            .map(name -> new NewTopic(name, 3, (short) 1))
                            .toList())
                    .all().get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void theProducerWaitsForEveryInSyncReplicaAndIsIdempotent() {
        Map<String, Object> config = producerFactory.getConfigurationProperties();

        assertThat(config).containsEntry(ProducerConfig.ACKS_CONFIG, "all");
        assertThat(String.valueOf(config.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG))).isEqualTo("true");
        assertThat(String.valueOf(config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG))).isEqualTo("10000");
    }

    @Test
    void anEventRoundTripsThroughTheBrokerKeyedByPaymentWithoutTypeHeaders() throws Exception {
        PaymentEvent.PaymentAuthorized sent = new PaymentEvent.PaymentAuthorized(
                UUID.randomUUID(), UUID.randomUUID(), Instant.now().truncatedTo(ChronoUnit.MICROS),
                "merchant-123", 12500, "INR", "auth_" + UUID.randomUUID());
        String topic = PaymentEvents.topicOf(sent);

        SendResult<String, Object> ack =
                template.send(topic, PaymentEvents.keyOf(sent), sent).get(30, TimeUnit.SECONDS);
        assertThat(ack.getRecordMetadata().topic()).isEqualTo("payment.authorized");

        ConsumerRecord<String, String> received = readOne(topic, sent.paymentId().toString());

        assertThat(received.key()).isEqualTo(sent.paymentId().toString());
        // A consumer elsewhere reads plain JSON, and gets back exactly what was sent.
        assertThat(objectMapper.readValue(received.value(), PaymentEvent.PaymentAuthorized.class)).isEqualTo(sent);
        assertThat(received.value()).contains("\"occurredAt\":\"").doesNotContain("com.vivekpatel");
        assertThat(received.headers().lastHeader("__TypeId__")).as("no Java class name on the wire").isNull();
    }

    @Test
    void aTopicThatWasNeverCreatedFailsAtTheProducerInsteadOfAppearing() {
        // Why auto-creation is off: a typo is an error, not a new topic nobody reads.
        PaymentEvent.PaymentCreated event = new PaymentEvent.PaymentCreated(
                UUID.randomUUID(), UUID.randomUUID(), Instant.now(), "m-1", 100, "INR");

        long started = System.nanoTime();
        assertThatThrownBy(() -> template.send("payment.authorised", PaymentEvents.keyOf(event), event)
                        .get(30, TimeUnit.SECONDS))
                .isInstanceOfAny(ExecutionException.class, org.springframework.kafka.KafkaException.class)
                .hasStackTraceContaining("not present in metadata");
        // Bounded by max.block.ms (10s), not the 60s default.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(20));
    }

    /** A plain consumer, as another service would write one: no Spring, no shared classes. */
    private static ConsumerRecord<String, String> readOne(String topic, String key) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "round-trip-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        return r;
                    }
                }
            }
        }
        throw new AssertionError("Nothing with key " + key + " arrived on " + topic + " within 30s");
    }
}
