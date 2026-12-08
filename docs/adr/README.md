# Architecture decision records

One page per decision that someone would otherwise have to reverse-engineer from the code: what was
decided, what was rejected, and what it makes hard. Numbers are reserved by topic and filled in as
each decision is made and tested, so gaps in the list are decisions not yet written, not deleted
ones.

| ADR | Decision | Status |
|---|---|---|
| [004](0004-idempotency-keys.md) | Idempotency keys enforced by a database unique constraint, not a cache | Accepted · revised 2026-10-22 |
| [005](0005-transactional-outbox.md) | Events leave through a transactional outbox: written in the state change's transaction, drained by every instance with `SKIP LOCKED`; no broker on the payment path | Accepted |
| [006](0006-payment-state-machine.md) | The payment lifecycle is an explicit state machine with one door; races settled by an optimistic version | Accepted |
| [007](0007-at-least-once-messaging.md) | At-least-once delivery, idempotent consumers keyed on the event id, exactly-once business effects; never exactly-once delivery | Accepted · consumer side not built |
| [008](0008-processor-resilience.md) | Processor resilience: timeouts, bounded retry, circuit breaker and bulkhead, in that order of nesting; the rate limiter deliberately skipped; failures answered with errors, never invented outcomes | Accepted · rewritten 2026-11-15 |
