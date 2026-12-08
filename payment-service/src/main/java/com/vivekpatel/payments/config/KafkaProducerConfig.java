package com.vivekpatel.payments.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.kafka.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * How events are written to Kafka. Delivery settings ({@code acks}, idempotence, timeouts) are in
 * {@code application.yml}; this class only decides the bytes.
 *
 * <p>Keys are the payment id as a string. Values are JSON from the application's own
 * {@link ObjectMapper}, so timestamps are ISO-8601 text rather than the numbers spring-kafka's
 * default mapper writes - an event is a contract other services read, and a number has no time
 * zone to misread.
 *
 * <p><b>No type header.</b> spring-kafka's {@link JsonSerializer} adds {@code __TypeId__} naming
 * the Java class by default. A consumer that relies on it is coupled to this service's package
 * names, and a refactor here breaks it. Each topic carries one event type, so the topic already
 * says what the message is.
 */
@Configuration
public class KafkaProducerConfig {

    @Bean
    @SuppressWarnings({"unchecked", "rawtypes"})
    DefaultKafkaProducerFactoryCustomizer jsonEventsWithoutTypeHeaders(ObjectMapper objectMapper) {
        return factory -> {
            JsonSerializer<Object> values = new JsonSerializer<>(objectMapper);
            values.setAddTypeInfo(false);
            // The customizer is typed <?, ?>; this application's producer is <String, Object>.
            DefaultKafkaProducerFactory raw = factory;
            raw.setKeySerializer(new StringSerializer());
            raw.setValueSerializer(values);
        };
    }
}
