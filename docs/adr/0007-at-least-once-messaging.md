# ADR-007: At-least-once messaging, idempotent consumers, exactly-once business effects

- **Status:** Accepted. The producer side is built and tested; the consumer side is designed and its
  schema drafted, but not built yet (see [Status of the pieces](#status-of-the-pieces)).
- **Date:** 2026-12-04
- **Scope:** every event that leaves `payment-service` through Kafka, and every service that consumes one
- **Related:** [ADR-005](0005-transactional-outbox.md), the outbox that produces the events.
  [ADR-004](0004-idempotency-keys.md), the same idea at the HTTP edge.

## The words, precisely

These three terms get blurred, and the blur is where wrong claims come from. In this project they
mean:

| Term | Means | True here? |
|---|---|---|
| **At-least-once delivery** | Every event reaches the consumer one or more times. Never zero; sometimes two. | Yes, by design. |
| **Idempotent processing** | Processing the same event a second time changes nothing. | Required of every consumer. Designed; the ledger consumer is not built. |
| **Exactly-once business effects** | The *outcome* happens once (one ledger posting per capture), however many copies of the event arrive. | Yes, *as the product of the two above*: at-least-once delivery means nothing is lost, and idempotent processing means nothing is doubled. |

What this project never claims is exactly-once *delivery* - a message crossing a network to a
separate system exactly one time. Nothing provides it. A sender that gets no acknowledgement can't
tell "lost" from "arrived and the acknowledgement was lost", so it has two options: resend, and risk a
duplicate (at-least-once), or don't, and risk a loss (at-most-once). Exactly-once is not one of the
options.

## Context

Duplicates come from three places, and only one of them is under the consumer's control:

1. **The publisher.** Sending and marking published aren't atomic ([ADR-005](0005-transactional-outbox.md)).
   A crash between them resends. So does a send that timed out but had already reached the broker,
   and that one is common: `PaymentEventsEndToEndIT` freezes the broker, and *every* run delivers
   **21 messages for 20 events**.
2. **The producer.** It retries sends on its own. `enable.idempotence=true` makes the broker drop the
   producer's own retries within one session. It can't recognise the outbox's resend, which is a new
   send with a new sequence number.
3. **The consumer.** It processes an event, then commits its offset. A crash or a rebalance between
   the two means the next owner of the partition reads the event again.

Losing an event isn't acceptable either. A lost `payment.captured` is a capture the ledger never
posts, and the merchant is never paid.

## Decision

- **Delivery is at-least-once, end to end.** The outbox resends until the broker acknowledges.
  Consumers commit offsets only *after* their work has committed, never before.
- **The event id is the deduplication key.** It's generated once, when the outbox row is written (the
  row id *is* the event id), and every copy carries it in the payload: a resend, a producer retry, a
  redelivery after a rebalance. Two messages with the same event id are the same event. The
  redelivery test checks that a resent copy has the same event id, key, partition and payload.
- **A consumer records the event id in the same transaction as its effect, first.** For the ledger:

  ```sql
  BEGIN;
    INSERT INTO processed_events (event_id, consumer) VALUES (:eventId, 'ledger');  -- the gate
    INSERT INTO ledger_entries ... ;  -- debit
    INSERT INTO ledger_entries ... ;  -- credit
  COMMIT;
  -- then commit the Kafka offset
  ```

  A second copy hits `processed_events`' primary key, the transaction rolls back, nothing is posted,
  and the consumer acknowledges the message anyway: it's done, not failed.
- **A second guard sits in the effect itself.** `UNIQUE (event_id, account, direction)` on
  `ledger_entries` means one event can't post the same line twice, even if a future code path skips
  the `processed_events` check.
- **Consumers don't rely on order between topics.** Each event type has its own topic, and Kafka
  orders only within a partition. A consumer that needs a payment's lifecycle order checks the
  payment's state rather than assuming arrival order.

### Alternatives rejected

- **At-most-once:** commit the offset first, then process. A crash after committing the offset loses
  the event. For money, a lost posting is worse than a duplicate one, and a duplicate can be made
  harmless while a loss can't be undone.
- **"Kafka has exactly-once, turn it on."** Kafka's exactly-once semantics are real, and they're
  scoped. Idempotent producers plus transactions make a read-process-write loop *within Kafka* atomic:
  consume, produce, and commit offsets together. Our effect is a PostgreSQL write, which isn't in a
  Kafka transaction. And it can't help with the outbox's resend, which is a second, separate message
  as far as Kafka is concerned.
- **Store the consumer's offsets in PostgreSQL, in the same transaction as the effect.** It's a good
  technique, and it does make processing and position atomic: a crash can't reprocess a message. But
  it dedupes *positions*, not *events*. The outbox's resend is the same event at a *different offset*,
  and offset tracking would post it twice. The event-id check is needed anyway, and once it's there,
  it covers this case too.
- **Deduplicate in Redis, or in memory.** It's outside the effect's transaction (check, then write:
  two systems), it's lost on restart or eviction, and either loss turns a duplicate into a second
  posting. The same reasoning as [ADR-004](0004-idempotency-keys.md).
- **Make every effect naturally idempotent instead** ("set status = CAPTURED" rather than "add a
  posting"). It works where the effect is a state assignment, and that's why payment transitions are
  safe to repeat. A ledger *appends*, and an append is never naturally idempotent. It needs the
  explicit check.

## Consequences

**What this gives us**

- **Nothing is lost.** The outbox keeps an event until the broker has acknowledged it, and the
  consumer keeps its offset until the effect has committed.
- **Duplicates are harmless,** once the consumer exists: one posting per event, decided by a primary
  key in the same transaction.
- **The same pattern as the rest of the system.** The HTTP edge uses `Idempotency-Key` with a unique
  constraint (ADR-004). The processor call uses a request id reused on every retry (ADR-008). Kafka
  consumers use the event id with a primary key. Each one is "at-least-once in, exactly-once business
  effects out", enforced by a database constraint, never by a cache.

**What this makes hard**

- **Every consumer has to do it.** It's a rule, not a library. A consumer written without the
  `processed_events` insert double-posts on the first redelivery, and nothing about Kafka stops it.
  The unique index on `ledger_entries` is the backstop for the ledger; the next consumer has to bring
  its own.
- **Effects outside the database aren't covered.** The check makes *database* writes exactly-once. If
  a consumer sends an email or calls an API, that call can happen twice. It needs its own idempotency
  key passed to the other side, the way the processor call reuses its request id.
- **`processed_events` grows forever.** It can be pruned only past the longest window in which a
  duplicate can still arrive. That window is the outbox's retry span plus Kafka's retention, so
  pruning sooner can let a late duplicate through. No retention is built yet.
- **A message that always fails to process** blocks its partition, or is skipped and lost. It needs a
  dead-letter topic and a way to replay from it. That's not built.
- **"Exactly-once business effects" is only as true as the code is.** Until the ledger consumer exists,
  this ADR describes a contract the producer side keeps and the consumer side hasn't been written to
  yet. The README says so.

## Status of the pieces

| Piece | State |
|---|---|
| At-least-once publishing; resend until acknowledged | Built, tested (`OutboxPublisherIT`, `PaymentEventsEndToEndIT`) |
| Stable event id on every copy | Built, tested: a resend is the same event id, key, partition and payload |
| Duplicates observed, not just theorised | 21 messages for 20 events on every outage-test run |
| `processed_events` table and `ledger_entries` unique index | Schema drafted in `payment-service` V1; moves to `ledger-service` (Day 25) |
| Ledger consumer: marker first, effect, then offset | Not built |
| Consumer-side duplicate test (same event twice → one posting) | Not built; the test that proves the claim |
| Dead-letter topic | Not built |
| `processed_events` retention | Not built |
