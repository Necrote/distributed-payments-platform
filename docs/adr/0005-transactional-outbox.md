# ADR-005: Events leave through a transactional outbox

- **Status:** Accepted
- **Date:** 2026-12-04, written after the outbox (Day 20), its publisher (Day 21) and the outage tests (Day 23) were built and broken
- **Scope:** `payment-service`: every state change another service needs to hear about
- **Related:** [ADR-007](0007-at-least-once-messaging.md), what delivery this gives and what consumers
  must do about it. [ADR-006](0006-payment-state-machine.md), the transitions that produce events.

## Context

A payment's state change lives in PostgreSQL, and other services (the ledger first) learn about it
from Kafka. That's two systems with two commits, and there is no ordering of them that is safe on its
own:

- **Commit, then publish.** A crash, a broker outage or a failed send between the two leaves the
  database saying `CAPTURED` while nobody downstream ever hears. The ledger never posts, and nothing
  notices, because no error reached anyone.
- **Publish, then commit.** If the commit fails (a lock conflict, a constraint, the process dying),
  the ledger posts money for a capture that never happened. That's worse, because it's the record of
  money being wrong.
- **Publish inside the transaction.** A slow or dead broker now holds a database connection and row
  locks for as long as the send waits, and it fails the payment. Kafka's availability becomes the
  payment API's availability.

Two things have to be true together:

1. **A state change and its event are both recorded, or neither is.**
2. **The broker's health never decides whether a payment succeeds.**

## Decision

- **The event is a row, written in the payment's transaction.** `Outbox.record` inserts into
  `outbox_events` in the same transaction as the state change. It's `Propagation.MANDATORY`: called
  outside a transaction, it throws, so an event can't be committed separately from its change by
  accident.
- **The row's id is the event id.** It's generated once, at the write, and every later copy of the
  message carries it. That's the identity consumers deduplicate on ([ADR-007](0007-at-least-once-messaging.md)).
- **The row says where it's going:** `event_type` is the topic, `aggregate_id` (the payment id) is the
  key, `payload` is the JSON exactly as it will be sent.
- **No Kafka on the payment path, enforced.** `NoBrokerOnThePaymentPathTest` reads the compiled
  classes of the domain, service, persistence and outbox packages and fails if any refers to a Kafka
  or spring-kafka type. Only `OutboxPublisher`, in its own package, talks to the broker.
- **Every instance publishes, and they don't need to coordinate.** Every 500ms, each instance locks up to 100
  unpublished rows with `FOR UPDATE SKIP LOCKED`, sends each one and waits for the broker's
  acknowledgement (`acks=all`), and marks it published, all in one transaction. `SKIP LOCKED` means
  instances take different rows, never the same one, and never wait for each other. No leader
  election.
- **One payment's events are published in order, even across instances.** A row is eligible only when
  no earlier event for the same payment is still unpublished. Without that rule, instance B could send
  a payment's `authorized` while instance A still holds its `created`. A partial index (V4) keeps the
  check cheap.
- **A failure stops the batch, and the schedule backs off.** A failed send records `attempts` and
  `last_error` (with the root cause), the batch stops, and the next run waits 1s, then 2s, 4s… up to
  30s, reset by the first success. Rows are taken in order of failed attempts, then age, so a row that
  can never be sent goes to the back instead of blocking every batch.
- **Depth is a metric.** `outbox.unpublished` and `outbox.oldest.unpublished.age` are gauges, and
  `outbox.published` and `outbox.publish.failures` are counters.

### Alternatives rejected

- **Dual write** (`save(); kafka.send();` in either order). See Context: each order has a failure that
  loses an event or invents one.
- **A distributed transaction (XA) across PostgreSQL and Kafka.** Kafka doesn't take part in XA.
  Even where two-phase commit is available, it couples the payment's availability to every
  participant's, and a coordinator crash leaves locks held in doubt. The problem it would solve is
  solved more cheaply by consumers that deduplicate.
- **Kafka transactions.** They make a set of Kafka writes (and consumer offsets) atomic with each
  other. They don't include a PostgreSQL commit, so they leave the dual write exactly where it was.
- **Change data capture (Debezium reading the write-ahead log).** It's not rejected; it's deferred. It
  replaces the poller, not the outbox table: the event still has to be written in the transaction.
  It gives lower latency and no polling queries, in exchange for Kafka Connect to run, a replication
  slot that fills the disk with WAL if it stalls, and a coupling to the database's internals. I'd
  switch when polling latency or load is measured to hurt. The depth and age metrics are how that
  would show.
- **Publishing from the request thread after commit, with a retry.** The retry lives in memory, so it
  dies with the process, and that's exactly the crash this exists for.
- **Event sourcing**, where the events *are* the state. It removes the dual write by having only one
  write, but it remakes the whole persistence model for a problem one table solves.

## Consequences

**What this gives us**

- **Atomicity of change and event.** One commit holds both or neither: they're one PostgreSQL
  transaction. What's tested is the part that could be got wrong. Recording an event outside a
  transaction throws (`OutboxIT.anEventCannotBeRecordedOutsideATransaction`), and each transition
  writes exactly its event: a decline writes `payment.failed`, an unknown outcome only the creation,
  and a replay nothing.
- **Payments don't depend on the broker.** Shown twice:
  - On the real stack, with the Kafka container stopped: payments kept succeeding and the outbox grew.
  - In `mvn verify` (`PaymentEventsEndToEndIT`), with the broker frozen by `docker pause`: 10
    payments each succeeded in under 2s, 20 events waited, and after unpausing all 20 arrived.
- **Several instances drain the outbox together.** Two instances drained a 2,000-event backlog on the
  real stack, split 902 / 1,098, in about 6s, with 0 duplicates. `OutboxPublisherIT` repeats it with
  300 events and two concurrent publishers, and shows locked rows are skipped, not waited for.

**What this makes hard**

- **Delivery is at-least-once, not exactly-once delivery.** Sending and marking aren't atomic: a crash
  after the broker acknowledges and before the commit leaves the row unpublished, and it's sent again.
  A send that times out may still have reached the broker, and that's sent again too. That case isn't
  rare: in the outage test it happens on every run, 21 messages for 20 events. Consumers must
  deduplicate, and that's [ADR-007](0007-at-least-once-messaging.md).
- **The outage is silent.** While the broker is down, payments succeed, so nothing errors. The only
  symptom is the outbox growing and its oldest event getting older. Alerting on those two gauges is
  required, not optional. The gauges exist; the alert doesn't yet (Phase 6).
- **Latency.** An event leaves up to one poll interval (500ms) after its commit, plus the send.
- **A publishing batch holds a connection while it sends.** That's one connection per instance,
  bounded: each send waits at most `delivery.timeout.ms` (30s), and the first failure ends the batch.
- **Order holds only where Kafka keeps it.** Published in order per payment, but each event type has
  its own topic, so there's no order between one payment's events on different topics, and none
  across payments.
- **The table only grows.** Published rows aren't deleted yet. A retention sweep (delete published rows
  older than N days) is needed before real volume.
- **A row that can never be sent is retried forever**, at the back of the queue. There's no maximum
  attempts and no parking table; `attempts` and `last_error` show it, but nothing alerts on it.

## Status of the pieces

| Piece | State |
|---|---|
| Event row in the state change's transaction, `MANDATORY` | Built, tested (`OutboxIT`: outside a transaction it throws) |
| No broker on the payment path | Built, enforced (`NoBrokerOnThePaymentPathTest`) |
| Polling publisher, `SKIP LOCKED`, every instance | Built, tested (`OutboxPublisherIT`), shown with two instances on the real stack |
| Per-payment publish order across instances | Built, tested |
| Stop on failure, back off 1s–30s, failed rows to the back | Built, tested; the backoff found on the real stack |
| Depth and age metrics | Built, tested; no alert yet (Phase 6) |
| Survives a broker outage, drains on recovery | Built, tested end to end (`PaymentEventsEndToEndIT`) |
| Retention of published rows | Not built |
| Parking a row that keeps failing | Not built |
| CDC instead of polling | Deferred, not rejected |
