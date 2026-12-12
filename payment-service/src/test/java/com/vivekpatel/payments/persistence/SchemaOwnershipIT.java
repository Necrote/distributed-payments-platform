package com.vivekpatel.payments.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * payment-service's migrations end with only payment-service's tables. The ledger's tables were
 * drafted in V1 and dropped by V5: ledger-service owns them now, in its own schema and migrations.
 * Only the JDBC slice and Flyway start here.
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class SchemaOwnershipIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void theLedgersTablesAreNotInThisServicesSchema() {
        assertThat(jdbc.queryForObject("SELECT to_regclass('public.ledger_entries')", String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT to_regclass('public.processed_events')", String.class)).isNull();
    }

    @Test
    void whatIsLeftIsExactlyThisServicesTables() {
        assertThat(jdbc.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'",
                String.class))
                .containsExactlyInAnyOrder("payments", "idempotency_keys", "payment_attempts", "refunds", "outbox_events");
    }

    @Test
    void theDropIsAVersionedMigration() {
        assertThat(jdbc.queryForObject(
                "SELECT description FROM flyway_schema_history WHERE version = '5' AND success", String.class))
                .isEqualTo("drop ledger tables");
    }
}
