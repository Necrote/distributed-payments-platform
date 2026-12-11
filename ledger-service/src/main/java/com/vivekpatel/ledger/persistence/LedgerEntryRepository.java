package com.vivekpatel.ledger.persistence;

import com.vivekpatel.ledger.domain.LedgerEntry;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Reads and appends. {@code save} on a {@link LedgerEntry} is always an INSERT (it's
 * {@code Persistable} and always new), and there is no update path to call: the entity is
 * {@code @Immutable}, and the database role can't UPDATE anyway.
 */
public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    List<LedgerEntry> findByPaymentIdOrderByCreatedAt(UUID paymentId);
}
