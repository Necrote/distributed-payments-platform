# Distributed Payments Platform

**A payment platform built to survive the things that actually go wrong: duplicate requests, timed-out
dependencies, redelivered messages, and traffic that arrives faster than the database can serve it.**

Java 21 · Spring Boot 3 · PostgreSQL · Kafka · Redis · Kubernetes · Resilience4j · OpenTelemetry · Gatling

[![ci](https://github.com/Necrote/distributed-payments-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/Necrote/distributed-payments-platform/actions/workflows/ci.yml)

> **Status: Phase 4 started (`v0.1` tagged).** `payment-service` runs end to end in Docker: create,
> fetch, capture and refund through an enforced state machine, on PostgreSQL, tested in CI against a
> real PostgreSQL. `POST /payments` is idempotent, and it authorises each new payment with the
> processor simulator, with bounded latency, bounded retries, a circuit breaker and a bulkhead,
> recording every attempt. Every state change other services care about records its event in a
> transactional outbox, in the same transaction, so payments succeed with Kafka down; a publisher
> drains it to Kafka from every instance at once. **Nothing consumes the events yet: the ledger and
> reconciliation are not built.**
> The rest of this README describes the target design; [the roadmap](#roadmap-and-honest-status)
> says exactly which parts are real today.

---

## What problem does this solve?

Taking a payment is easy. Making each payment have **exactly-once business effects** (one charge,
one ledger posting) however often a request is retried or a message redelivered is the hard part.
It stays hard because every interesting failure happens between two systems rather than inside one:

- the client's HTTP request times out and it retries — did the first attempt charge the card?
- the database commit succeeds and the Kafka publish fails — the payment says `AUTHORIZED` and no
  downstream service will ever hear about it;
- the message broker redelivers an event after a consumer rebalance — the ledger posts twice;
- two support agents click *capture* at the same moment — one payment, two captures;
- the processor gets slow rather than failing, so nothing errors, nothing alerts, and every request
  thread in the service ends up waiting on it.

This project implements a payment lifecycle where each of those has a named, tested answer, and where
you can reproduce the failure yourself in about thirty seconds.

## Run it

You need Docker. Nothing else - the image builds the service with its own JDK and Maven.

```bash
git clone https://github.com/Necrote/distributed-payments-platform.git
cd distributed-payments-platform
docker compose up -d --build --wait     # PostgreSQL, payment-service, processor-simulator; returns once all are healthy
```

Ports on your machine: the API is on `8080`, the simulator on `8081`, and PostgreSQL on `15432`.

Create a payment (amounts are minor units - `12500 INR` is ₹125.00):

```bash
curl -i -X POST http://localhost:8080/payments \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-827361' \
  -d '{"merchantId":"merchant-123","amount":12500,"currency":"INR","paymentMethodToken":"tok_test_123","externalReference":"order-827361"}'
```

```http
HTTP/1.1 201
Location: http://localhost:8080/payments/e440f939-9c4b-40ea-bdc6-8372845dea64

{"id":"e440f939-...","merchantId":"merchant-123","amount":12500,"currency":"INR","status":"AUTHORIZED",...}
```

The simulator declines about 5% of authorisations on purpose, so you may occasionally see
`"status":"FAILED"`. A decline is a business outcome, so it's still a `201`.

Send the exact same request again: `200`, the same payment, `Idempotent-Replayed: true`, and no
second row. Now reuse the key with a different amount:

```bash
curl -i -X POST http://localhost:8080/payments \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-827361' \
  -d '{"merchantId":"merchant-123","amount":999,"currency":"INR","paymentMethodToken":"tok_test_123","externalReference":"order-827361"}'
```

```http
HTTP/1.1 422
Content-Type: application/problem+json

{"type":"about:blank","title":"Idempotency-Key reused with a different request","status":422,
 "detail":"Idempotency-Key 'order-827361' was already used for payment e440f939-... with a different
  request body. Differing fields: amount. To retry that payment, resend its original body unchanged.
  To create a new payment, use a new Idempotency-Key.",
 "instance":"/payments","idempotencyKey":"order-827361","originalPaymentId":"e440f939-...",
 "differingFields":["amount"]}
```

Then try the other things that should fail, and see how they fail:

```bash
curl http://localhost:8080/payments/<id>                     # 200, the payment
curl -X POST http://localhost:8080/payments/<id>/capture     # 200, CAPTURED
curl -X POST http://localhost:8080/payments/<id>/capture     # 409: CAPTURED cannot move to CAPTURED
curl -X POST http://localhost:8080/payments -H 'Content-Type: application/json' \
  -d '{"merchantId":"m","amount":1,"currency":"XYZ","paymentMethodToken":"t"}'   # 400, names the field
```

To make the processor misbehave on purpose - slow, failing, duplicating, down - see
[Failure handling](#failure-handling): one curl per failure mode.

### Kafka (Phase 4, in progress)

```bash
docker compose --profile phase4 up -d --wait    # adds the broker; kafka-init creates the topics and exits
docker exec dpp-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
```

Six topics, created explicitly because auto-creation is off on purpose: `payment.created`,
`payment.authorized`, `payment.captured`, `payment.failed`, `payment.refunded`, `ledger.posted`. A
mistyped topic name fails at the producer instead of quietly creating a topic nobody reads.

- **Two listeners, and the wrong one hangs.** From your machine (IDE, tests) the broker is
  `localhost:29092`. From inside the compose network it's `kafka:9092`. Point a container at
  `kafka:29092` and it connects, is told to use `localhost:29092`, and then hangs on metadata with no
  error. That was reproduced: `kafka:9092` listed the topics in 3s, and `kafka:29092` was still hanging
  at 40s.
- **On Windows Git Bash**, prefix `docker exec` commands with `MSYS_NO_PATHCONV=1`, or Git Bash rewrites
  `/opt/kafka/...` into a Windows path and the command isn't found.
- **What exists today:** the broker, the topics, a producer configured with `acks=all` and idempotence,
  and the event contract (`PaymentEvent`, a sealed interface of five records). `KafkaRoundTripIT`
  round-trips an event through a real broker.
- **The outbox.** Creating, authorising, failing or capturing a payment writes its event into
  `outbox_events` in the same transaction as the change. There is no Kafka call anywhere on that path,
  so the broker being down can't fail a payment.
- **The publisher.** Every instance polls every 500ms, locks up to 100 unpublished rows with
  `FOR UPDATE SKIP LOCKED`, sends each to its topic keyed by payment id, and marks it published.
  Instances take different rows and never wait for each other. A failed send records `attempts` and
  `last_error`, stops the batch, and backs off from 1s up to 30s. Delivery is **at-least-once**: a
  crash between sending and marking sends the event again, and consumers must deduplicate on
  `eventId`.
- **What was shown on the real stack:** with Kafka stopped, payments kept succeeding and the backlog
  grew; restarted, it drained within seconds. With two instances and a 2,000-event backlog, they split
  it 902 and 1,098, drained it in about 6s, and Kafka held 2,222 messages with 2,222 distinct event ids,
  so none was published twice.
- **Watch it:** outbox depth is the leading indicator that publishing has stalled, because payments
  keep succeeding while it grows.

  ```bash
  curl http://localhost:8080/actuator/metrics/outbox.unpublished
  curl http://localhost:8080/actuator/metrics/outbox.oldest.unpublished.age
  ```
- **Ordering, precisely.** "Kafka preserves order" is false as stated. Kafka preserves order *within a
  partition*, and that is why the key is the payment id. What that buys, and what it doesn't:
  - **Within a partition, order holds.** The key picks the partition (murmur2 of the key, modulo the
    partition count), so within one topic all of a payment's events are in one partition, in the order
    they were published. The publisher publishes them in order, even across instances.
  - **Not across topics.** Each event type has its own topic. With the same key and the same partition
    count, a payment lands in the same partition *number* in every topic. Those are still different
    partitions, though, and nothing orders one against another: a consumer of `payment.captured` and
    `payment.refunded` can see them in either order.
  - **Not across payments.** Different payments are in different partitions. Nothing may depend on
    one payment's events arriving before another's.

  Shown on the real stack, with 6 payments created and captured, each payment's three events were all
  in one partition number:

  ```bash
  for t in payment.created payment.authorized payment.captured; do
    MSYS_NO_PATHCONV=1 docker exec dpp-kafka /opt/kafka/bin/kafka-console-consumer.sh \
      --bootstrap-server localhost:9092 --topic $t --from-beginning --timeout-ms 8000 \
      --property print.partition=true --property print.key=true --property print.value=false \
      | grep <payment-id>
  done
  # Partition:1 815cc494-...   (created)
  # Partition:1 815cc494-...   (authorized)
  # Partition:1 815cc494-...   (captured)
  # 6655e98e-... was Partition:0 in all three
  ```

  Over the whole of `payment.created` (1,117 messages), the payments split 398 / 371 / 348 across
  partitions 0, 1 and 2. `OutboxPublisherIT` pins the same thing: it computes the partition from the
  key and checks it in every topic.
- **Producer metrics** are at `/actuator/prometheus`. Spring Boot binds the Kafka client's own
  metrics. After those 6 payments:
  `kafka_producer_record_send_total 18.0`, `kafka_producer_record_error_total 0.0`,
  `kafka_producer_record_retry_total 0.0`.
  The error counter is cumulative per producer, so alert on its rate, not on whether it is zero.

  ```bash
  curl -s localhost:8080/actuator/prometheus | grep -E '^kafka_producer_record_(send|error|retry)_total'
  ```

Every error is an RFC 7807 `application/problem+json` body. The full API is at
<http://localhost:8080/swagger-ui.html>. On Windows PowerShell, `curl` is an alias for
`Invoke-WebRequest`. Use `curl.exe` or Git Bash instead.

Run the tests (unit tests plus integration tests against a throwaway PostgreSQL and Kafka via
Testcontainers; needs Docker and JDK 21): `cd payment-service && mvn verify`. Tear down with
`docker compose down -v`.

**Phase 4 in `mvn verify`.** `PaymentEventsEndToEndIT` runs the whole path with nothing called by
hand: payments are created over HTTP, the scheduled publisher drains the outbox, and a plain consumer
reads the topics.
- **Publish:** a created-then-captured payment's three events arrive on their topics, keyed by
  payment id, each with its payload, and each outbox row is marked published.
- **Redelivery:** with `published_at` set back to null, which is the state a crash between send and
  commit leaves, the event goes again as an identical message.
- **Outage:** with the broker frozen by `docker pause`, payments keep succeeding, and the outbox
  fills to 20 events while the publisher fails and backs off. Unpaused, all 20 arrive. Every run so
  far has delivered **21 messages for 20 events**: the send in flight when the broker froze timed
  out, then landed anyway when the broker woke, and the outbox sent it again. The test allows that
  duplicate and requires it to be the same message.

Every wait is Awaitility polling up to 90s, never a sleep, and every consumer reads from `earliest`
in a fresh group. The class closes its Spring context when it finishes (`@DirtiesContext`), and
`@Testcontainers` is declared first so Spring shuts down before the containers stop. The first run
had neither, and the cached context's scheduler kept polling a stopped PostgreSQL.

## Architecture

```mermaid
flowchart LR
    client["Merchant / client<br/><i>synthetic data only</i>"]

    subgraph platform["Distributed Payments Platform"]
        payment["<b>payment-service</b><br/>lifecycle, idempotency,<br/>state machine, outbox"]
        ledger["<b>ledger-service</b><br/>append-only double entry,<br/>idempotent consumer"]
        kafka[["Kafka<br/><i>at-least-once</i>"]]
    end

    processor["<b>processor-simulator</b><br/>configurable failure modes:<br/>slow / 500 / 429 / outage"]
    postgres[("PostgreSQL<br/><i>authoritative store</i>")]
    redis[("Redis<br/><i>cache only</i>")]

    client -->|"REST + Idempotency-Key"| payment
    payment -->|"HTTP, timeout + retry<br/>+ circuit breaker"| processor
    payment -->|"state + outbox_events<br/>in ONE transaction"| postgres
    payment -.->|"read-through cache;<br/>never the source of truth"| redis
    payment -->|"polling publisher<br/>drains the outbox"| kafka
    kafka -->|"key = paymentId"| ledger
    ledger -->|"entries + processed_events<br/>in ONE transaction"| postgres
```

| Service | Responsibility |
|---|---|
| `payment-service` | The only public API. Owns the payment state machine, idempotency, the transactional outbox, and every call to the processor. |
| `processor-simulator` | A fake external processor whose only job is to fail on demand: slow, 500, 429, intermittent, duplicate response, total outage. |
| `ledger-service` | Consumes payment events and posts append-only double-entry ledger lines. Idempotent, because Kafka delivers at least once. |

### Who owns which tables

The two services share one PostgreSQL instance locally, and **not one table**:

| | payment-service | ledger-service |
|---|---|---|
| Schema | `public` | `ledger` |
| Tables | `payments`, `idempotency_keys`, `payment_attempts`, `refunds`, `outbox_events` | `ledger_entries`, `processed_events` |
| Migrations | its own Flyway, V1–V5 | its own Flyway, run as `ledger_owner` |
| Connects as | `payments` | `ledger_app`: INSERT and SELECT on its two tables, nothing else |

The ledger's tables were first drafted in payment-service's V1, to keep the data model in one
place. Day 25 moved them: ledger-service creates them in its own schema, and payment-service's V5
drops its copies, refusing to drop them if they have rows. Two services writing one table is a
shared database with extra steps: neither could change "its" table without coordinating with the
other. Now the only way data crosses between them is a Kafka event.

**Append-only is enforced by the database, not by a comment.**
- ledger-service runs as `ledger_app`, which can INSERT and SELECT and nothing more. It is not the
  tables' owner, because an owner can always UPDATE and a GRANT can't take that away. The owner,
  `ledger_owner`, only runs migrations.
- An UPDATE, DELETE or TRUNCATE on `ledger_entries` or `processed_events` fails with
  `permission denied`, both in `LedgerSchemaIT` and on the real stack:

  ```bash
  docker exec -e PGPASSWORD=ledger_app dpp-postgres psql -h localhost -U ledger_app -d payments \
    -c "UPDATE ledger.ledger_entries SET amount_minor = 1"
  # ERROR:  permission denied for table ledger_entries
  ```

- Reading payment-service's tables is refused the same way.
- **The service checks its own grants before it starts** (`AppendOnlyGuard`). If its role could
  UPDATE, DELETE or TRUNCATE the ledger, or owns it, it refuses to start. This exists because of a
  real mistake on Day 25:
  - A jar built during a mutation check, while UPDATE was temporarily granted, was run against the
    real database.
  - It applied that grant, and the service ran happily with it. The test had proven the source,
    not what was deployed.
  - Now that deployment fails at startup, with the reason.

**Not yet symmetric:** payment-service still connects as `payments`, the database superuser, so
nothing at the database level stops *it* from writing the ledger's tables. Giving it a
non-superuser role of its own, as the ledger has, is the remaining step.

## Why this architecture?

- **PostgreSQL is authoritative, everything else is derived.** Redis can be down and payments stay
  correct. Kafka can be down and payments stay correct; the events queue up in an outbox table and
  drain when it comes back.
- **Idempotency is enforced by a database unique constraint, not by a cache lookup.** A cache makes
  the check fast; only the constraint makes it *true* under concurrency.
- **The state change and its event are written in one transaction** (transactional outbox), because
  `save(); kafka.send();` is two operations that can half-succeed.
- **At-least-once delivery, idempotent processing, exactly-once business effects.** The broker is
  allowed to redeliver; the consumer records `event_id` in the same transaction as its writes, so a
  replay posts nothing. Delivery itself is never claimed to be better than at-least-once, because
  nothing's is. See [Delivery semantics](#delivery-semantics).
- **The transactional outbox and the semantics have ADRs:**
  [ADR-005](docs/adr/0005-transactional-outbox.md) and [ADR-007](docs/adr/0007-at-least-once-messaging.md).
- **Money is a `long` of minor currency units plus a currency code.** `12500 INR` is ₹125.00. There
  is no floating point anywhere near an amount.

## Idempotency

A client whose `POST /payments` times out can't tell whether the payment was created. Its only safe
move is to retry, sometimes while the first attempt is still running. So the client sends an
`Idempotency-Key` header (scoped per merchant), and the service guarantees **three properties**:

1. **A retry never creates a second payment**, even when it arrives while the first is in flight.
2. **A retry gets the original answer**: the first response, byte for byte, not the payment's
   current state.
3. **A reused key with a different request is rejected** with a `422`, never answered with the
   first payment.

**How it works, in four steps:**

1. Fingerprint the request: SHA-256 of the parsed body, keys sorted, no whitespace.
2. In **one** database transaction: insert a row into `idempotency_keys` under
   `UNIQUE (merchant_id, idempotency_key)`, insert the payment, and store the response on the key
   row.
3. If the insert hits that unique constraint, the key was already used. That transaction is now
   dead, so recovery happens *after* it rolls back: read the stored row in a fresh transaction.
4. Same fingerprint → replay the stored response with `200`. Different fingerprint → `422`.

The request that created the payment then authorises it, and replaces the stored response with what
it actually returns, so a later replay matches. A replay never calls the processor.

The full reasoning, the alternatives rejected, and what this makes hard are in
[ADR-004](docs/adr/0004-idempotency-keys.md).

| Same key, and… | Response | Writes |
|---|---|---|
| first time seen | `201 Created`, `Location` | one payment, one key row, one transaction |
| same request again | `200 OK`, the **original** body, byte-identical, `Idempotent-Replayed: true` | nothing |
| same request, first still creating | waits on the unique index, then `200` (first committed) or `201` (first rolled back) | at most one payment either way |
| same request, first still calling the processor | `200` with the `CREATED` snapshot, because the final answer doesn't exist yet | nothing |
| same request, first got a `504` | the same `504`, `Idempotent-Replayed: true` | nothing |
| **different** request | `422`, naming the original payment and the differing fields | nothing |

**How "same request" is decided.** The request is fingerprinted as the SHA-256 of its *parsed* body,
serialised with keys sorted at every level and no whitespace. A client that sends the same fields in
a different order, or with different spacing, has sent the same request and gets the replay.
Changing any value, including the card token, is a different request.

**Why a different body is a `422` and never a replay.** Suppose the key first charged ₹125.00 and is
reused for ₹9,999.00. A replay would answer `200`, and the client would record ₹9,999 as charged
while we charged ₹125. A silent success is the expensive failure. It surfaces weeks later in
reconciliation, far from its cause. The `422` fails at the bug, and its message is written so the
client developer can fix their own code without contacting us: which payment the key belongs to,
which fields changed (names only, never values), and the two ways out.

**Why the database decides, and not a check in code or a cache.** "Look for the key, insert it if
absent" has a gap that two simultaneous requests can both fit through. The unique constraint has no
gap: a concurrent retry *waits* on the index until the first transaction ends. Then it either finds
the key (the first committed, so it replays) or doesn't (the first rolled back, so it creates). Redis
isn't the safeguard either. It isn't in the payment's transaction, a failover can lose a key it had
acknowledged, and `allkeys-lru` eviction can delete one under memory pressure. Each of those makes
a retry look new, which is a second charge. Redis may later make the lookup *faster*; the constraint
stays what makes it *true*.

**Why the recovery runs outside the transaction.** Once the duplicate-key error fires, PostgreSQL
refuses every further statement in that transaction. Catching the error inside it and reading the
stored row there fails, and it fails three different ways, all reproduced. So the catch lives a
layer up, and the read gets a transaction of its own.

### The evidence

Each property is tested against a real PostgreSQL (Testcontainers), with real threads:

| Property | Test | What it shows |
|---|---|---|
| 1. No second payment, under concurrency | `PaymentControllerIT` (20 threads) | 20 identical requests released together by a latch: **one `201`, nineteen `200`s, 20 identical ids, one row**. 20 is twice the connection pool, on purpose. |
| 1. …including mid-flight | `PaymentApplicationServiceIT` | The first transaction is held open, and `pg_stat_activity` confirms the retry is *waiting on the lock*. Commit → the retry replays. Roll back → the retry creates. One row either way. |
| 1. Key and payment are atomic | `PaymentApplicationServiceIT` | The key row is flushed, then the payment insert fails: afterwards, **no key row and no payment**. |
| 2. The original answer | `PaymentControllerIT` | The second response *string-equals* the first. After the payment is captured, a replay still says `AUTHORIZED`, and the processor isn't called again. |
| 3. Different body → 422 | `PaymentControllerIT` | 12500 then 999 with one key → `422`, still exactly one payment, at 12500. Neither amount appears in the error. |
| "Same request" is semantic | `PaymentControllerIT`, `CanonicalRequestHashTest` | A reordered, re-spaced body replays (`200`, not `422`). The hash is pinned to a SHA-256 vector computed independently. |

## Payment flow

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant P as payment-service
    participant DB as PostgreSQL
    participant X as processor-simulator
    participant K as Kafka
    participant L as ledger-service

    C->>P: POST /payments (Idempotency-Key: order-827361)
    P->>DB: BEGIN · INSERT idempotency_keys · INSERT payment (CREATED) · COMMIT
    Note over P,DB: The unique constraint on (merchant_id, idempotency_key)<br/>is what makes a retry safe. A duplicate key is not an<br/>error path - it is the replay path.
    P->>DB: BEGIN · payment -> PROCESSING · INSERT payment_attempts (PENDING) · COMMIT
    Note over P,DB: Committed before the call, so a crash leaves evidence.<br/>No transaction or connection is held during the call.
    P->>X: POST /authorize (timeout 2s, bounded retry, circuit breaker)
    X-->>P: 200 approved
    P->>DB: BEGIN · attempt -> SUCCESS · payment -> AUTHORIZED · INSERT outbox_events · COMMIT
    Note over P,DB: One transaction. Either both facts are true<br/>or neither is.
    P-->>C: 201 Created
    loop polling publisher
        P->>DB: SELECT ... WHERE published_at IS NULL FOR UPDATE SKIP LOCKED
        P->>K: publish payment.authorized (key = paymentId)
        P->>DB: mark published_at
    end
    K->>L: payment.authorized (may be delivered more than once)
    L->>DB: BEGIN · INSERT processed_events · INSERT debit · INSERT credit · COMMIT
    Note over L,DB: A redelivery violates the processed_events primary key,<br/>the transaction rolls back, and nothing is posted twice.
```

## Failure handling

Every processor failure this service handles can be reproduced on the running stack with one curl:
flip the simulator's mode, then create a payment. Why each is handled the way it is - and which
resilience patterns were deliberately *not* used - is in
[ADR-008](docs/adr/0008-processor-resilience.md).

### Reproduce it

Two helpers, in bash (Git Bash on Windows): `pay` creates a payment and prints the status and time;
`attempts` shows the latest rows of `payment_attempts`.

```bash
PAY='{"merchantId":"demo","amount":12500,"currency":"INR","paymentMethodToken":"tok_test_123"}'
pay() { curl -s -w '  -> HTTP %{http_code} in %{time_total}s\n' -X POST http://localhost:8080/payments -H 'Content-Type: application/json' -d "$PAY"; }
attempts() { docker exec dpp-postgres psql -U payments -d payments -c "SELECT outcome, error_code, call_count, latency_ms FROM payment_attempts ORDER BY created_at DESC LIMIT 3"; }
fresh() { curl -s -X PUT 'http://localhost:8081/control/mode?mode=NORMAL' >/dev/null; sleep 11; for i in $(seq 20); do pay >/dev/null; done; }
```

Then, for each mode, run the curl, then `pay`, then `attempts`. **Run `fresh` between rows.** The
circuit breaker judges the last 20 calls, so failures from one row count towards the next: run the
table straight through and the breaker opens partway, exactly as designed. `fresh` resets the
simulator and waits out an open breaker, then fills the window with 20 successes (about 15s).

| Failure | One curl | What you'll see |
|---|---|---|
| Processor refuses (rate limit) | `curl -X PUT 'http://localhost:8081/control/mode?mode=HTTP_429'` | `201`, `"status":"FAILED"`; attempt `FAILURE`, `HTTP_429`. Refused, so no money moved |
| Processor errors | `curl -X PUT 'http://localhost:8081/control/mode?mode=HTTP_500'` | `504`, names the payment; attempt `UNKNOWN`, `HTTP_500`, not retried. It may have failed before the charge or after it |
| Processor never answers | `curl -X PUT 'http://localhost:8081/control/mode?mode=TIMEOUT'` | `504` after ~2s; attempt `TIMEOUT`, `READ_TIMEOUT`; payment stays `PROCESSING`, never `FAILED` |
| Processor too slow | `curl -X PUT 'http://localhost:8081/control/mode?mode=SLOW'` | The same `504` after ~2s: the same outcome, a different cause. The processor will still approve, 10s later |
| Background noise | `curl -X PUT 'http://localhost:8081/control/mode?mode=INTERMITTENT&failureRate=0.05'` | Run `for i in $(seq 40); do pay; done`: about 1 in 20 is a `504`, and the breaker stays `CLOSED` |
| Answer delivered twice | `curl -X PUT 'http://localhost:8081/control/mode?mode=DUPLICATE_RESPONSE'` | `201`, `AUTHORIZED`; **one** attempt row with `call_count` 2: the answer was cut off, the retry got it again |
| Processor fails, keeps failing | `curl -X PUT 'http://localhost:8081/control/mode?mode=HTTP_500'` | Run `for i in $(seq 10); do pay; done`, then `pay`: the 11th is a `503` in milliseconds with `Retry-After: 10`, and nothing was created. The breaker is `OPEN` |
| Processor recovers | `curl -X PUT 'http://localhost:8081/control/mode?mode=NORMAL'` | After 10s the breaker goes `HALF_OPEN` on its own; three payments later, `CLOSED` |
| An outage that ends by itself | `curl -X PUT 'http://localhost:8081/control/mode?mode=OUTAGE'` | Run `for i in $(seq 45); do pay; sleep 1; done`: `504`s, then `503`s once the breaker opens, then `201`s. 30s of `503` from the processor, then it recovers with no second curl |
| Processor slow, flooded | `curl -X PUT 'http://localhost:8081/control/mode?mode=SLOW&latency=1500ms'` | Flood it (below): 20 at a time get `201` (about 100 across the flood), the rest `503` at once. The bulkhead holds 20 in flight, so reads stay fast |
| Processor down | `docker compose stop processor-simulator` | `201`, `FAILED` in up to ~2s; one attempt with `call_count` 3, `CONNECT_FAILED`. After about 4 payments, `503`. Bring it back with `docker compose start processor-simulator` |

Back to normal at any point with `curl -X PUT 'http://localhost:8081/control/mode?mode=NORMAL'`. If the
breaker is open, give it 10s. Watch it with `curl http://localhost:8080/actuator/circuitbreakers` and
`curl http://localhost:8080/actuator/circuitbreakerevents/processor`.

The flood for the bulkhead row: 300 payments at once, counted by status.

```bash
seq 300 | xargs -P 300 -I{} curl -s -o /dev/null -w '%{http_code}\n' -X POST http://localhost:8080/payments -H 'Content-Type: application/json' -d "$PAY" | sort | uniq -c
```

The `504` says the payment may or may not have been charged, names it, and says not to create a new
one. The `503` means the breaker is open or too many payments are already waiting on the processor:
nothing was created or charged, so retry after `Retry-After` with the same key. A decline can't be
forced, but `NORMAL` declines about 5% on purpose: a `201` with `"status":"FAILED"`.

### Every failure, and where it's proven

| Failure | What happens                                                                     | Where it is demonstrated |
|---|----------------------------------------------------------------------------------|---|
| Client retries the same request | Same payment returned, no second charge                                          | `PaymentControllerIT`, `PaymentApplicationServiceIT` |
| Same key, different payload | `422`, never a silent replay of a different amount                               | `PaymentControllerIT.sameIdempotencyKeyWithDifferentPayloadIsRejected` |
| Two concurrent captures | One wins on the optimistic-lock version, the other gets `409`, never retried     | `PaymentControllerIT`, `PaymentApplicationServiceIT` (20 runs each) |
| Processor declines | `FAILED`, decline code recorded, a `201`. A return value, not an exception, so a breaker can't count it | `PaymentControllerIT`, `ProcessorClientTest` |
| Processor slow | A timeout bounds each wait; the bulkhead caps payments in flight at 20, so reads keep their threads (p95 61 ms under a flood, vs 1,119 ms without it) | `ProcessorClientTest`, `BulkheadIT`, [ADR-008](docs/adr/0008-processor-resilience.md) |
| Processor answers twice | One authorisation, one attempt row: a retry with the same request id counts the call, and the database refuses a second row | `PaymentControllerIT.aDuplicatedAnswerIsOneAttemptWithOneAuthorisation` |
| Processor returning 500 | `504`, attempt `UNKNOWN`, payment stays `PROCESSING`, not retried; counted by the circuit breaker | `ProcessorClientTest`, `PaymentAuthorizerTest` |
| Processor times out | `504` in ~2s, attempt `TIMEOUT`, payment stays `PROCESSING`, never `FAILED` (built); reconciliation (*Phase 3*) | `PaymentControllerIT.processorTimeoutIsABounded504AndTheAttemptIsTimeoutNotFailure` |
| Connection refused or broken | Up to 3 attempts inside a total deadline, backoff with jitter, same request id every time, one attempt row with the calls counted | `PaymentAuthorizerTest`, `PaymentControllerIT` |
| Processor down, or mostly failing | After 10 failed calls (50% of a 20-call window) the breaker opens: `503` in milliseconds, nothing created. It probes itself after 10s | `CircuitBreakerIT.theFullLifecycle`, [ADR-008](docs/adr/0008-processor-resilience.md) |
| A realistic 5% error rate | The breaker stays closed: zero trips in 100,000 simulated calls, and none in 200 real payments | `CircuitBreakerIT.productionThresholdsIgnore5PercentNoiseButOpenOnARealOutage` |
| Kafka down | Payments still succeed (each under 2s with the broker frozen), the outbox fills, the publisher records failed attempts and backs off; resumed, the backlog drains and every event arrives | `PaymentEventsEndToEndIT.withTheBrokerPausedPaymentsKeepSucceedingAndTheBacklogDrainsWhenItReturns` |
| Event sent twice (crash between send and mark, or a send that timed out but landed) | The copy is the same message: same event id, key, partition and payload, so it can be dropped on the event id | `PaymentEventsEndToEndIT.aCrashBetweenSendAndMarkSendsTheEventAgainAsTheSameMessage` |
| Duplicate Kafka delivery, at the consumer | `processed_events` makes the second delivery a no-op                             | *Phase 4: the ledger isn't built* |
| Redis down | Correct, just slower, the cache is never the source of truth                     | *Phase 5* |
| Connection pool exhausted | Reproduced deliberately, measured, then fixed                                    | *Phase 8* |

## Consistency model

Within `payment-service`, a payment and its idempotency key and its outbox event are **strongly
consistent** - one PostgreSQL transaction. Across services the model is **eventual consistency**: for
a short window a payment can be `CAPTURED` while the ledger has not posted yet. That is a design
choice, not a defect, and the API is honest about it; the ledger endpoint can legitimately return
"not posted yet". The alternative, a distributed transaction across both services, trades a
significant amount of availability for a guarantee this domain does not need.

## Delivery semantics

Three different claims, and each one is true for its own reason.
[ADR-007](docs/adr/0007-at-least-once-messaging.md) has the full argument.

**1. At-least-once delivery.** Every event reaches Kafka one or more times, never zero.
- **Why it's at least once:** the event is written in the same transaction as the payment change
  ([ADR-005](docs/adr/0005-transactional-outbox.md)). The publisher keeps resending it until the
  broker acknowledges it, and consumers commit their offset only after their work commits.
- **Why it can be more than once:**
  - Sending and marking the row published are two steps. A crash between them resends.
  - A send that times out may already have arrived. The sender can't tell, so it resends.
  - Not a theory: the outage test gets **21 messages for 20 events** on every run.

**2. Idempotent processing.** Handling the same event twice changes nothing.
- **Why:** the event id is generated once, when the outbox row is written, and every copy carries
  it. The consumer inserts that id into `processed_events` in the same transaction as its effect,
  *first*. A second copy hits the primary key, rolls back, posts nothing, and is acknowledged.
- **Backstop:** `UNIQUE (event_id, account, direction)` on `ledger_entries` stops one event posting a
  line twice even if that check is skipped.

**3. Exactly-once business effects.** One capture produces one ledger posting.
- **Why:** it's the product of the two above. At-least-once delivery means nothing is lost, and
  idempotent processing means nothing is doubled.
- **The same shape is used at every boundary,** always enforced by a database constraint, never a
  cache:
  - The HTTP edge: `Idempotency-Key`, [ADR-004](docs/adr/0004-idempotency-keys.md).
  - The processor call: one request id reused on every retry,
    [ADR-008](docs/adr/0008-processor-resilience.md).

**What's real today:**
- The producer side is built and tested: resends, a stable event id, and the same message on every
  copy.
- The HTTP edge and the processor call are built and tested.
- **The ledger consumer isn't built.** Its tables exist in ledger-service's own schema, insert-only
  for the service's role, and until the consumer exists and
  has a test that delivers the same event twice and gets one posting, the Kafka half of claim 3 is a
  design, not a result.

**What this project never claims** is that a message is *delivered* only once. A sender that gets no acknowledgement
can't tell a lost message from a lost acknowledgement. It can resend and risk a duplicate, or not and
risk a loss. Kafka's own transactional guarantee is real, but it covers writes *within Kafka*. It
doesn't include our PostgreSQL commit, and it can't recognise the outbox's resend, which is a
second message as far as Kafka is concerned.

## Testing

`cd payment-service && mvn verify` runs both suites. Mutation testing is a separate goal:
`mvn test-compile org.pitest:pitest-maven:mutationCoverage`.

| Suite | What it covers | Runs on |
|---|---|---|
| Unit (`*Test`) | Domain rules, the canonical hash, the HTTP contract with the service mocked, and `ProcessorClient` over real HTTP to an in-process fake | `mvn test`, no Docker |
| Integration (`*IT`) | Real PostgreSQL via Testcontainers: transactions, constraints, concurrency, and the full authorisation flow | `mvn verify`, needs Docker |
| Mutation (PIT) | Whether the unit tests would *notice* a change to `domain` and `service` | CI job, gated |

**Concurrency is tested with real threads against a real database,** never with `Thread.sleep`:
20 identical `POST /payments` with one key, released by a latch, give exactly one row and 20
responses carrying the same id. Two simultaneous captures give exactly one capture, run 20 times,
plus a deterministic twin that forces the stale read.

**Mutation score, measured, not chosen** (PIT 1.16, `domain` + `service`, unit tests only):

| Date | Killed | Score | Test strength | Line coverage |
|---|---|---|---|---|
| 2026-10-19, first run | 77 / 121 | 64% | 87% | 75% |
| 2026-10-19, after killing the weakest survivors | 91 / 121 | 75% | 99% | 76% |
| 2026-10-30, processor integration | 130 / 156 | 83% | 98% | 87% |
| 2026-11-02, bounded retries | 158 / 187 | 84% | 96% | 89% |
| 2026-11-05, circuit breaker | 172 / 202 | 85% | 96% | 90% |
| 2026-11-13, bulkhead, one attempt per request id | 187 / 217 | 86% | 96% | 90% |
| 2026-11-25, transactional outbox | 203 / 223 | **91%** | 97% | 94% |

- **Line coverage moved one point, and mutation score moved eleven.** The `Payment` entity's lines
  were already *executed* by other tests, but nothing asserted on them. Deleting the state-machine
  guard from `Payment.transitionTo` survived. So did removing the positive-amount check, and a
  `<` → `<=` boundary in `Money` formatting that would print zero as `-0.00`. Each now has a test.
- **The gate caught new code.** The processor integration first measured 72%, which failed the build.
  The new authorisation logic only had integration tests, so it got unit tests rather than a lower
  gate.
- **The CI gate is 91**, the measured whole percentage. PIT rounds before comparing, so a lost kill
  can pass if the score still rounds to the gate. Disabling `PaymentAuthorizerTest` fails the build.
  That was checked before trusting the gate. The gate goes up as the score does.
- **What's left:** seven survivors that change no behaviour: `target == null` in
  `PaymentStatus.canTransitionTo`, which `EnumSet.contains(null)` already makes false; five in
  `PaymentAuthorizer` (a log condition, Resilience4j's metrics-only `onComplete`, a nanosecond
  boundary on the deadline, and a null check whose mutant ends the same way); and one in
  `IdempotentPaymentCreator` that looks up a null key, finds nothing, and gives the same `503`. The
  other 13 unkilled mutants are in code only the integration tests reach,
  mostly refunds and `IdempotencyKey`. PIT doesn't run Testcontainers, so that code
  is well tested but not mutation-tested. `ProcessorClient` is outside PIT's scope too: it's tested,
  but the score says nothing about it.

## Roadmap and honest status

**Works today**

- `POST /payments`, `GET /payments/{id}`, `POST /payments/{id}/capture`, `POST /payments/{id}/refund`.
- A state machine that rejects illegal transitions with `409` and names the current status, all 49
  state pairs tested. See [ADR-006](docs/adr/0006-payment-state-machine.md).
- Money as `long` minor units + ISO-4217 currency, validated at the API (`400`, never a `500`).
- PostgreSQL schema owned by Flyway; Hibernate only validates it.
- Two services, two schemas: ledger-service owns `ledger.ledger_entries` and
  `ledger.processed_events` through its own migrations, and its database role can only INSERT and
  SELECT on them, so an UPDATE is a permission error. It refuses to start if that's ever not true.
  See [Who owns which tables](#who-owns-which-tables).
- Idempotent `POST /payments`: replay with the original response, `422` for a reused key with a
  different body, proven under concurrency against a real PostgreSQL. See [Idempotency](#idempotency).
- Optimistic locking on the payment row: two simultaneous captures give exactly one capture, and
  the loser gets a `409` that tells it to fetch the payment before retrying.
- Real authorisation over HTTP: `POST /payments` moves `CREATED → PROCESSING → AUTHORIZED | FAILED`,
  with explicit connect and read timeouts and no transaction held during the call. A `payment_attempts`
  row is written before the call and completed after it: one row per processor request id, so retries
  and a duplicated answer count calls on it rather than adding rows.
- Bounded retries: up to 3 attempts for connection failures, with exponential backoff and jitter, the
  same request id on every call, and a total deadline. A read timeout uses up that deadline, so the
  client gets a `504` in ~2s rather than ~6.6s. Declines, `4xx` and `5xx` are never retried.
- A circuit breaker on every processor call, with thresholds chosen against a 5% background error
  rate ([ADR-008](docs/adr/0008-processor-resilience.md)). An open breaker answers `503` with
  `Retry-After` before anything is written, and probes the processor on its own. Its state is at
  `/actuator/circuitbreakers`.
- A bulkhead: at most 20 payments creating and authorising at once. The rest get `503` immediately,
  before anything is written, so a slow processor can't take every request thread. Measured: reads
  under a 300-client flood stay as fast as with no flood. Why a bulkhead still matters with virtual
  threads is in [ADR-008](docs/adr/0008-processor-resilience.md).
- `processor-simulator`, switchable at runtime with one curl: `/authorize` handles all eight modes,
  `NORMAL`, `SLOW` (with a settable latency), `TIMEOUT`, `HTTP_500`, `HTTP_429`, `INTERMITTENT` (with a
  settable failure rate), `DUPLICATE_RESPONSE` and `OUTAGE`, and answers a repeated request id with its
  original answer.
- Uniform RFC 7807 errors; OpenAPI/Swagger UI generated from the controllers.
- CI on every push: unit tests and Testcontainers integration tests against a real PostgreSQL and Kafka,
  plus a PIT mutation-score gate set from a measured score. See [Testing](#testing).
- Multi-stage Docker image (JRE-only Alpine runtime, non-root user) and `docker compose up`.

**Not built yet - and the gaps this leaves today**

- **The `Idempotency-Key` is still optional.** A `POST` without one creates a payment with no
  replay protection, so a client that retries it gets a second payment. Making the header required
  is next. Expired keys are not swept yet either, so they keep replaying past 24h.
- **A brief `429` isn't retried**, so it fails the payment outright.
- **No reconciliation.** A payment left in `PROCESSING` by a timeout or a `5xx` stays there, and so
  does one whose process died mid-call. A payment can also stay `CREATED` if the process dies right
  after creating it. Nothing finds these yet, and a retry with the same key only replays.
- **The first payments into a dead processor end `FAILED`.** Until the breaker has seen 10 failed calls
  (about 4 payments), each gets a `201` with `status: FAILED`, and its key replays that. Only after
  that is it a clean `503`. The same happens to a request that slips past the breaker check just as it
  opens.
- **Capture and refund don't call the processor.** They only change state here. `processor-simulator`
  still returns `501` for `/capture`, `/refund` and `/control/reset`.
- **An attempt row keeps only its last call's outcome.** Since retries share a row, the outcomes of
  earlier failed calls are in the logs, not the table.
- **Events are published but nothing consumes them, and there's no ledger.** Published rows are never
  deleted yet, so the outbox table only grows. A refund records no
  event either: `payment.refunded` means confirmed, and refunds only reach `REFUND_PENDING`.
  `GET /payments/{id}/ledger` returns `501`. `ledger-service` has its schema, its roles and its
  entity, but no consumer yet, and it isn't in docker-compose yet: run it with
  `cd ledger-service && mvn spring-boot:run` after `docker compose up -d`.
- **payment-service runs as the database superuser.** The ledger's role is locked down; payment-service's
  isn't yet, so the database doesn't stop it from touching the ledger's schema.
- **Concurrency is proven for capture only.** Two simultaneous captures give exactly one `200`
  and one `409`, and the test fails if `@Version` is removed. Refund takes the same path but has
  no race test of its own yet.
- **No auth.** Anyone who can reach port 8080 can call the API and read the actuator. The actuator is
  read-only as a stopgap: exposing `circuitbreakers` had also exposed a write operation that let
  anyone force the breaker open or switch it off, so every non-`GET` under `/actuator` now gets `405`.
- No Redis, no metrics dashboards, no Kubernetes, no load-test numbers. Nothing on this page is a
  performance claim beyond the measured runs in ADR-008, which were on one laptop.

**Deliberately out of scope - known limitations, not oversights**

- **Full refunds only.** No partial refunds: a second refund of the same payment would be a double
  reversal, and the schema enforces one active refund per payment.
- **No disputes or chargebacks, and no authorisation expiry.** Each is a lifecycle of its own. The
  seven-state machine is enough to show the pattern, and why it stops there is in
  [ADR-006](docs/adr/0006-payment-state-machine.md).
- **Single currency per payment, with fixed minor-unit exponents** (INR/USD 2, JPY 0). No FX.

| Phase | Scope | Status |
|---|---|---|
| 1 | Payment lifecycle, state machine, PostgreSQL, OpenAPI, Docker | Done |
| 2 | Idempotency, unique constraints, optimistic locking, concurrency tests | **In progress**: idempotent create and concurrent capture done; required key and expiry sweep next |
| 3 | Processor simulator, timeouts, retry, circuit breaker, bulkhead (`v0.1`) | Done, tagged `v0.1`. Reconciliation of unknown outcomes deferred |
| 4 | Kafka, transactional outbox, ledger service, idempotent consumers (`v0.2`) | **In progress**: broker, topics, producer config, event contract, outbox and multi-instance publisher done; the ledger consumer next |
| 5 | Redis cache and idempotency acceleration, measured | Not started |
| 6 | OpenTelemetry, Prometheus, Grafana, structured logging | Not started |
| 7 | Kubernetes, Helm, probes, HPA scaling experiments | Not started |
| 8 | Gatling, HikariCP experiment, incident postmortems (`v1.0`) | Not started |


