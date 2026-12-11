package com.vivekpatel.ledger.domain;

/**
 * Which side of the entry a line is on. Amounts are always positive and the sign lives here, so
 * there is exactly one way to write a given movement.
 */
public enum Direction {
    DEBIT,
    CREDIT
}
