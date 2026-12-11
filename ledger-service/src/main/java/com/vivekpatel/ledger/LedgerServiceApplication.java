package com.vivekpatel.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Phase 4. Boots, migrates its own schema ({@code ledger}) as {@code ledger_owner}, connects as
 * {@code ledger_app}, and exposes actuator. Nothing consumes events until the consumer exists (Day 26).
 *
 * <p>Committing an empty service early is deliberate: it makes the service boundary a decision in
 * the commit history rather than a refactor later, and it keeps the CI matrix honest from the day
 * the module appears.
 */
@SpringBootApplication
public class LedgerServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(LedgerServiceApplication.class, args);
    }
}
