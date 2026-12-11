package com.vivekpatel.ledger.persistence;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Refuses to start the service if the database would let it change history.
 *
 * <p>Append-only is enforced by grants: the service's role may INSERT and SELECT on the ledger and
 * nothing else, and it must not own the tables, because an owner can always UPDATE. A test proves
 * the migration grants exactly that. But a test proves the <i>source</i>, and the database applies
 * whatever was <i>deployed</i>. On Day 25 a stale jar, built while a test temporarily granted
 * UPDATE, migrated the real database with that grant, and the service ran happily with it. This
 * checks what the running service can actually do, against the live database, after migrations
 * and before it does anything else - and fails startup if it's more than append.
 */
@Component
public class AppendOnlyGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AppendOnlyGuard.class);
    static final List<String> APPEND_ONLY_TABLES = List.of("ledger.ledger_entries", "ledger.processed_events");
    private static final List<String> FORBIDDEN = List.of("UPDATE", "DELETE", "TRUNCATE");

    private final JdbcTemplate jdbc;

    public AppendOnlyGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        verify();
    }

    /** Throws if the connected role could modify or remove any ledger row. */
    public void verify() {
        String role = jdbc.queryForObject("SELECT current_user", String.class);
        List<String> problems = new ArrayList<>();
        for (String table : APPEND_ONLY_TABLES) {
            String owner = jdbc.queryForObject(
                    "SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = ?::regclass", String.class, table);
            if (role.equals(owner)) {
                problems.add(role + " owns " + table + ", and an owner can always UPDATE and DELETE");
            }
            for (String privilege : FORBIDDEN) {
                Boolean has = jdbc.queryForObject(
                        "SELECT has_table_privilege(current_user, ?, ?)", Boolean.class, table, privilege);
                if (Boolean.TRUE.equals(has)) {
                    problems.add(role + " has " + privilege + " on " + table);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The ledger is not append-only for this service: "
                    + String.join("; ", problems) + ". Fix the grants; do not start.");
        }
        log.info("Append-only verified: {} can INSERT and SELECT on {}, nothing more", role, APPEND_ONLY_TABLES);
    }
}
