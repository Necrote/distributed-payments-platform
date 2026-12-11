package com.vivekpatel.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.vivekpatel.ledger.domain.AccountType;
import com.vivekpatel.ledger.domain.Direction;
import com.vivekpatel.ledger.domain.LedgerEntry;
import com.vivekpatel.ledger.persistence.AppendOnlyGuard;
import com.vivekpatel.ledger.persistence.LedgerEntryRepository;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * The service boundary, proven against a real PostgreSQL with the real roles - not described.
 *
 * <p>The container runs the same {@code infra/postgres/ledger-roles.sql} that docker-compose runs.
 * The service then starts exactly as in production: Flyway migrates as {@code ledger_owner}, and the
 * application's datasource - the {@link JdbcTemplate} below - is {@code ledger_app}. There's no
 * {@code @ServiceConnection} on purpose: it would connect the application as the container's
 * superuser, and every "permission denied" below would quietly succeed instead.
 */
@SpringBootTest
@Testcontainers
class LedgerSchemaIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../infra/postgres/ledger-roles.sql"),
                    "/docker-entrypoint-initdb.d/10-ledger-roles.sql");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=ledger");
        registry.add("spring.datasource.username", () -> "ledger_app");
        registry.add("spring.datasource.password", () -> "ledger_app");
        registry.add("spring.flyway.user", () -> "ledger_owner");
        registry.add("spring.flyway.password", () -> "ledger_owner");
    }

    /** Connected as ledger_app: what the running service can do, and nothing more. */
    @Autowired
    JdbcTemplate app;

    @Autowired
    LedgerEntryRepository entries;

    @Test
    void theServiceRunsAsTheApplicationRoleNotTheOwner() {
        assertThat(app.queryForObject("SELECT current_user", String.class)).isEqualTo("ledger_app");
    }

    @Test
    void bothTablesLiveInTheLedgerSchemaOwnedByTheMigrationRole() {
        List<Map<String, Object>> tables = app.queryForList("""
                SELECT schemaname, tablename, tableowner FROM pg_tables
                WHERE tablename IN ('ledger_entries', 'processed_events') ORDER BY tablename
                """);
        assertThat(tables).containsExactly(
                Map.of("schemaname", "ledger", "tablename", "ledger_entries", "tableowner", "ledger_owner"),
                Map.of("schemaname", "ledger", "tablename", "processed_events", "tableowner", "ledger_owner"));
    }

    @Test
    void theApplicationRoleCanAppendAndRead() {
        UUID payment = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        UUID ref = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        app.update("INSERT INTO processed_events (event_id, consumer) VALUES (?, 'ledger')", event);
        entries.saveAll(List.of(
                LedgerEntry.line(ref, payment, AccountType.CUSTOMER_RECEIVABLE, Direction.DEBIT, 12500, "INR", event, now),
                LedgerEntry.line(ref, payment, AccountType.MERCHANT_PAYABLE, Direction.CREDIT, 12500, "INR", event, now)));

        assertThat(entries.findByPaymentIdOrderByCreatedAt(payment)).hasSize(2);
        assertThat(app.queryForObject("""
                SELECT sum(amount_minor) FILTER (WHERE direction = 'DEBIT')
                     = sum(amount_minor) FILTER (WHERE direction = 'CREDIT')
                FROM ledger_entries WHERE transaction_ref = ?
                """, Boolean.class, ref)).as("debits equal credits").isTrue();
    }

    @Test
    void anUpdateOnLedgerEntriesIsRefusedByTheDatabase() {
        assertPermissionDenied("UPDATE ledger_entries SET amount_minor = 1", "table ledger_entries");
    }

    @Test
    void soAreDeleteAndTruncate() {
        assertPermissionDenied("DELETE FROM ledger_entries", "table ledger_entries");
        assertPermissionDenied("TRUNCATE ledger_entries", "table ledger_entries");
    }

    @Test
    void processedEventsIsInsertOnlyToo() {
        // A marker that can be removed is a duplicate posting waiting to happen.
        assertPermissionDenied("UPDATE processed_events SET consumer = 'x'", "table processed_events");
        assertPermissionDenied("DELETE FROM processed_events", "table processed_events");
    }

    @Test
    void theApplicationRoleCannotChangeTheSchema() {
        assertPermissionDenied("CREATE TABLE ledger.balances (account varchar(64), balance bigint)",
                "schema ledger");
        assertThatThrownBy(() -> app.execute("ALTER TABLE ledger_entries ADD COLUMN balance bigint"))
                .isInstanceOf(DataAccessException.class)
                .rootCause().hasMessageContaining("must be owner of table ledger_entries");
    }

    @Test
    void theApplicationRoleCannotReachAnotherServicesTables() throws SQLException {
        // Stand-in for payment-service's tables in the same database: created by the superuser, in
        // public, with no grant to the ledger. The ledger can't read them, let alone write.
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = admin.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS public.payments (id uuid PRIMARY KEY, status varchar(16))");
        }
        assertPermissionDenied("SELECT * FROM public.payments", "table payments");
        assertPermissionDenied("UPDATE public.payments SET status = 'CAPTURED'", "table payments");
    }

    @Test
    void theDatabaseRejectsWhatTheDesignForbids() {
        UUID event = UUID.randomUUID();
        String insert = """
                INSERT INTO ledger_entries (id, transaction_ref, payment_id, account, direction, amount_minor, currency, event_id)
                VALUES (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), ?, ?, ?, 'INR', ?)
                """;
        // A negative amount: the sign belongs to the direction.
        assertThatThrownBy(() -> app.update(insert, "CUSTOMER_RECEIVABLE", "DEBIT", -100, event))
                .hasMessageContaining("ledger_amount_positive");
        // An account that isn't in the chart.
        assertThatThrownBy(() -> app.update(insert, "SUSPENSE", "DEBIT", 100, event))
                .hasMessageContaining("ledger_account_known");
        // The same event posting the same line twice: the backstop behind processed_events.
        app.update(insert, "CUSTOMER_RECEIVABLE", "DEBIT", 100, event);
        assertThatThrownBy(() -> app.update(insert, "CUSTOMER_RECEIVABLE", "DEBIT", 100, event))
                .hasMessageContaining("uq_ledger_event_account_direction");
    }

    @Test
    void aSecondDeliveryOfTheSameEventHitsTheProcessedEventsKey() {
        UUID event = UUID.randomUUID();
        app.update("INSERT INTO processed_events (event_id, consumer) VALUES (?, 'ledger')", event);
        assertThatThrownBy(() ->
                app.update("INSERT INTO processed_events (event_id, consumer) VALUES (?, 'ledger')", event))
                .hasMessageContaining("processed_events_pkey");
    }

    @Test
    void theStartupGuardPassesForTheApplicationRoleAndRefusesTheOwner() {
        // This context started, so the guard already passed for ledger_app. Pointed at the owner -
        // what a misconfigured datasource would connect as - it refuses.
        new AppendOnlyGuard(app).verify();

        JdbcTemplate asOwner = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), "ledger_owner", "ledger_owner"));
        assertThatThrownBy(() -> new AppendOnlyGuard(asOwner).verify())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ledger_owner owns ledger.ledger_entries")
                .hasMessageContaining("ledger_owner has UPDATE on ledger.ledger_entries");
    }

    @Test
    void theStartupGuardRefusesARoleThatWasGrantedMoreThanAppend() throws SQLException {
        // The Day 25 incident, reproduced: a role that is not the owner but was granted UPDATE.
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = admin.createStatement()) {
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledger_lax') "
                    + "THEN CREATE ROLE ledger_lax LOGIN PASSWORD 'ledger_lax'; END IF; END $$");
            s.execute("GRANT USAGE ON SCHEMA ledger TO ledger_lax");
            s.execute("GRANT SELECT, INSERT, UPDATE ON ledger.ledger_entries TO ledger_lax");
            s.execute("GRANT SELECT, INSERT ON ledger.processed_events TO ledger_lax");
        }
        JdbcTemplate lax = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), "ledger_lax", "ledger_lax"));
        assertThatThrownBy(() -> new AppendOnlyGuard(lax).verify())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ledger_lax has UPDATE on ledger.ledger_entries")
                .hasMessageNotContaining("owns");
    }

    private void assertPermissionDenied(String sql, String object) {
        // Spring wraps the driver's error; PostgreSQL's own words are in the root cause.
        assertThatThrownBy(() -> app.execute(sql))
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("42501")) // insufficient_privilege
                .rootCause().hasMessageContaining("permission denied for " + object);
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
