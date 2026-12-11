package com.vivekpatel.ledger.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/**
 * One line of the ledger, and the design of the ledger, written down before any of it was built.
 *
 * <p>Everything below was decided first; the implementation is mechanical once the rules are clear,
 * and the rules are the part an interviewer will probe.
 *
 * <h2>1. Double entry, in one sentence</h2>
 *
 * Every movement of money is recorded twice: once as a debit and once as a credit, of equal
 * magnitude, in the same database transaction. Nothing is ever recorded once.
 *
 * <pre>
 * Capture of Rs. 125.00 (12500 minor units, INR):
 *     DEBIT   CUSTOMER_RECEIVABLE   12500 INR
 *     CREDIT  MERCHANT_PAYABLE      12500 INR
 *
 * Refund of the same payment - the mirror image, never an edit of the rows above:
 *     DEBIT   MERCHANT_PAYABLE      12500 INR
 *     CREDIT  CUSTOMER_RECEIVABLE   12500 INR
 * </pre>
 *
 * <h2>2. The invariant</h2>
 *
 * <pre>
 * SUM(debits) = SUM(credits)
 * </pre>
 *
 * per {@code transaction_ref}, and globally across the whole table. It holds after every committed
 * transaction, and it is asserted directly in the tests - not approximated by "the totals looked
 * right". If it ever fails, the ledger is wrong and everything built on top of it is wrong too, so
 * this is the one assertion that is allowed to be paranoid.
 *
 * <h2>3. Append-only</h2>
 *
 * There is no UPDATE and no DELETE on {@code ledger_entries}. A mistake is corrected by posting a
 * reversing entry, which leaves both the error and the correction visible - that is what makes the
 * table an audit trail rather than a report. Enforce it with a database GRANT (the application role
 * gets INSERT and SELECT only), not with a comment: a comment is a wish, a GRANT is a rule.
 *
 * <p>The practical consequence: a balance is a query ({@code SUM} over entries), not a column.
 * Nothing in this service stores a running total, because a stored balance and its entries can
 * disagree, and then you have two answers and no truth. If that query ever becomes slow, the fix is
 * a materialised snapshot with a measured refresh strategy - and a performance document explaining
 * the trade-off - not a mutable column added quietly.
 *
 * <h2>4. Idempotency (the part that makes this a distributed-systems project)</h2>
 *
 * Kafka delivers at least once. After a rebalance or a crash between processing and offset commit,
 * the same {@code PaymentCaptured} event arrives again. So the consumer does this, all inside ONE
 * transaction:
 *
 * <pre>
 * BEGIN
 *   INSERT INTO processed_events (event_id, consumer) VALUES (?, 'ledger');  -- PK violation on replay
 *   INSERT INTO ledger_entries ... (the debit)
 *   INSERT INTO ledger_entries ... (the credit)
 * COMMIT
 * </pre>
 *
 * On a duplicate delivery the first INSERT violates the primary key, the transaction rolls back,
 * nothing is posted, and the consumer acknowledges the message anyway. That is the whole trick:
 * <b>at-least-once delivery plus an idempotent consumer equals exactly-once business effects</b>.
 * Say it that way. Do not say the system has exactly-once delivery, because it does not, and the
 * person interviewing you will know.
 *
 * <p>Order matters: insert the marker FIRST. Posting the entries first and marking afterwards is
 * the same transaction and therefore equally atomic here, but the marker-first shape is the one
 * that keeps working if the entries ever move to a different store.
 *
 * <h2>5. What this deliberately is not</h2>
 *
 * No chart of accounts beyond three entries ({@code CUSTOMER_RECEIVABLE}, {@code MERCHANT_PAYABLE},
 * {@code PLATFORM_FEE}), no multi-currency conversion, no accounting periods, no settlement or
 * payout cycle, no partial refunds. Each of those is a real feature of a real ledger and each is
 * out of scope here; say so in the README's Known Limitations section. "I scoped it to the part
 * that demonstrates the principle" is a strong answer. "I ran out of time" is not, and they sound
 * identical unless you wrote the scope down first.
 *
 * <h2>6. Where each rule lives now (Day 25)</h2>
 *
 * <ul>
 *   <li><b>Own schema.</b> {@code ledger_entries} and {@code processed_events} are in schema
 *       {@code ledger}, created by this service's {@code V1__ledger_schema.sql}; payment-service's
 *       V5 dropped its drafts.</li>
 *   <li><b>Append-only.</b> The service connects as {@code ledger_app}: INSERT and SELECT only, and
 *       not the tables' owner, so the database answers an UPDATE or DELETE with "permission denied".
 *       This class is also {@code @Immutable} with no setters, so the application never tries.</li>
 *   <li><b>Accounts and directions</b> are enums here and CHECK constraints there.</li>
 *   <li><b>Still to come:</b> the invariant test, then the consumer (Day 26 on).</li>
 * </ul>
 */
@Entity
@Table(name = "ledger_entries", schema = "ledger")
@Immutable
public class LedgerEntry implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "transaction_ref", nullable = false, updatable = false)
    private UUID transactionRef;

    @Column(name = "payment_id", nullable = false, updatable = false)
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(name = "account", nullable = false, updatable = false, length = 64)
    private AccountType account;

    @Enumerated(EnumType.STRING)
    @Column(name = "direction", nullable = false, updatable = false, length = 6)
    private Direction direction;

    @Column(name = "amount_minor", nullable = false, updatable = false)
    private long amountMinor;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "event_id", nullable = false, updatable = false)
    private UUID eventId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** For JPA only. */
    protected LedgerEntry() {
    }

    private LedgerEntry(UUID transactionRef, UUID paymentId, AccountType account, Direction direction,
                        long amountMinor, String currency, UUID eventId, Instant createdAt) {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive; the sign is the direction");
        }
        if (currency == null || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO 4217 code");
        }
        this.id = UUID.randomUUID();
        this.transactionRef = Objects.requireNonNull(transactionRef, "transactionRef");
        this.paymentId = Objects.requireNonNull(paymentId, "paymentId");
        this.account = Objects.requireNonNull(account, "account");
        this.direction = Objects.requireNonNull(direction, "direction");
        this.amountMinor = amountMinor;
        this.currency = currency;
        this.eventId = Objects.requireNonNull(eventId, "eventId");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    /** One line. Lines are only ever written in balanced sets; posting them is the consumer's job. */
    public static LedgerEntry line(UUID transactionRef, UUID paymentId, AccountType account, Direction direction,
                                   long amountMinor, String currency, UUID eventId, Instant createdAt) {
        return new LedgerEntry(transactionRef, paymentId, account, direction, amountMinor, currency, eventId,
                createdAt);
    }

    /**
     * Always new: a ledger line is inserted once and never saved again, so {@code save} is always an
     * INSERT. Saving a line that already exists fails on the primary key rather than turning into an
     * update.
     */
    @Override
    public boolean isNew() {
        return true;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getTransactionRef() {
        return transactionRef;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public AccountType getAccount() {
        return account;
    }

    public Direction getDirection() {
        return direction;
    }

    public long getAmountMinor() {
        return amountMinor;
    }

    public String getCurrency() {
        return currency;
    }

    public UUID getEventId() {
        return eventId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
