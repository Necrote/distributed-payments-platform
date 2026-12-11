package com.vivekpatel.ledger.domain;

/**
 * The chart of accounts, kept deliberately tiny: three accounts demonstrate double entry; thirty
 * would be a different project. The database's {@code ledger_account_known} check lists the same
 * three, so adding one is a code change and a migration, on purpose.
 */
public enum AccountType {
    /** What the customer owes us for a captured payment. */
    CUSTOMER_RECEIVABLE,
    /** What we owe the merchant for it. */
    MERCHANT_PAYABLE,
    /** Our fee. Present in the chart; nothing posts to it yet. */
    PLATFORM_FEE
}
