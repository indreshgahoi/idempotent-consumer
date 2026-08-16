# idempotent-consumer

**Exactly-once side effects on an at-least-once queue — SQS + DynamoDB conditional writes, no FIFO, no locks.**

A reference implementation, in Java 21 / Spring Boot, of the pattern I use in production banking systems to stop duplicate SQS deliveries from becoming duplicate debits.

## The problem: FinEdge Bank, pre-debit charge recovery

FinEdge recovers service charges — SMS alert fees, cheque-book fees, locker rent — from customer accounts. An upstream billing system publishes a `ChargeDueEvent` to SQS for every charge that's due. A consumer picks each event up and, for that charge:

1. debits the customer's account via the core-banking API, and
2. sends a pre-debit notification.

SQS is at-least-once by design: a visibility-timeout expiry, a consumer crash mid-processing, or a DLQ redrive will all redeliver a message that was already handled. At FinEdge's volume — roughly 2M charges/day, bursty around month-end when most fees post — redeliveries aren't an edge case, they're a daily occurrence.

A duplicate delivery that causes a duplicate debit is not a bug ticket. It's a customer charged twice for a ₹25 SMS fee, a regulatory complaint, and a manual reversal process. The fix has to be structural, not "try to be careful in the handler."

Two constraints on the fix, from how FinEdge runs its queues:

- **No FIFO queues.** FIFO's per-message-group throughput ceiling doesn't work at this volume, especially at month-end peaks.
- **No distributed locks.** A lock service is another thing to run, monitor, and page on. Whatever protects against duplicates has to be a property of storage already in the stack, not a new moving part.

## How it works

Before doing anything, the consumer makes a **claim**: a DynamoDB `PutItem` on the charge's business key, guarded by a `ConditionExpression` that only succeeds if the key is unclaimed or its claim has expired. That claim is atomic — DynamoDB evaluates the condition server-side, so under concurrent delivery exactly one caller can win it. Only the winner runs the debit and the notification; everyone else gets told what to do with their copy of the message instead of guessing.

```mermaid
flowchart TD
    A[SQS: ChargeDueEvent] --> B["claim: PutItem chargeId\nConditionExpression:\nattribute_not_exists(pk)\nOR (state=IN_PROGRESS AND leaseUntil < now)"]
    B --> C{claim result}
    C -- "ACQUIRED" --> D[debit via core-banking API]
    D -- "success" --> E[send pre-debit notification]
    D -- "permanent failure" --> F["markFailed\n(ConditionExpression: state=IN_PROGRESS)"]
    E --> G["markDone\n(ConditionExpression: state=IN_PROGRESS)"]
    G --> H[ack: delete from queue]
    F --> I[forward to DLQ, then ack]
    C -- "DUPLICATE_DONE\n(already completed)" --> J[log for audit, ack: delete]
    C -- "DUPLICATE_IN_PROGRESS\n(lease still live)" --> K[do NOT ack]
    K --> L[visibility timeout expires]
    L --> M[SQS redelivers]
    M --> B
    C -- "DUPLICATE_FAILED\n(previously failed)" --> I
```

And the sequence for the case this whole repo exists to handle — the same charge delivered twice while the first delivery is still in flight:

```mermaid
sequenceDiagram
    participant SQS
    participant W1 as Worker A (1st delivery)
    participant DDB as DynamoDB (idempotency table)
    participant CB as Core Banking
    participant W2 as Worker B (redelivery)

    SQS->>W1: ChargeDueEvent(chargeId=X)
    W1->>DDB: PutItem X, state=IN_PROGRESS (conditional)
    DDB-->>W1: ACQUIRED
    W1->>CB: debit(X, ...)
    Note over SQS,W2: visibility timeout expires before W1 finishes -> redelivered
    SQS->>W2: ChargeDueEvent(chargeId=X)
    W2->>DDB: PutItem X, state=IN_PROGRESS (conditional)
    DDB-->>W2: ConditionalCheckFailedException (state=IN_PROGRESS, lease live)
    W2-->>SQS: do NOT ack
    CB-->>W1: debit succeeded
    W1->>DDB: UpdateItem X, state=DONE (conditional: state=IN_PROGRESS)
    DDB-->>W1: OK
    Note over SQS,W2: SQS redelivers X again later
    SQS->>W2: ChargeDueEvent(chargeId=X)
    W2->>DDB: PutItem X (conditional)
    DDB-->>W2: ConditionalCheckFailedException (state=DONE)
    W2-->>SQS: ack (drop, audited) — no second debit
```

## Why a conditional write, not a cache/get-then-act check

The naive fix — "check a cache or table for the key, and only proceed if it's not there" — has a race built in: two workers can both read "not seen" before either writes anything, and both proceed. Closing that race with an external lock (Redis `SETNX` with a lock service semantics, ZooKeeper, etc.) just relocates the coordination problem to a system you now also have to run and keep available.

A DynamoDB conditional `PutItem` doesn't have that race, because there is no separate read step to race against — the check and the write are the same atomic server-side operation.

| Approach | Duplicate-safe under concurrency? | Extra infra | Throughput ceiling |
|---|---|---|---|
| Get-then-act (read, then write if absent) | **No** — TOCTOU race between read and write | none | none |
| Distributed lock (Redis/ZooKeeper) around the handler | Yes | a lock service to run and page on | contention under load |
| FIFO SQS queue (per-group ordering + built-in dedup) | Yes, within a message group | none | one in-flight message per group ID — caps throughput |
| **DynamoDB conditional write (this repo)** | **Yes** — atomic, no separate read | none — DynamoDB is already in most AWS stacks | none; scales with table throughput, standard queue stays unordered and parallel |

## The state machine

The idempotency table has one item per `chargeId`, and the item's `state` plus a **lease** (an expiry timestamp on the claim) is the entire coordination mechanism. The lease exists so a worker that crashes *after* claiming but *before* finishing doesn't poison the key forever — a later redelivery can reclaim an expired lease, atomically, the same way it claims a fresh key.

| State | Meaning | What a redelivery does |
|---|---|---|
| *(absent)* | Never seen this chargeId | Claims it (`ACQUIRED`), runs the effect |
| `IN_PROGRESS`, lease live | Another worker holds the claim, still within its lease | Claim fails (`DUPLICATE_IN_PROGRESS`) — message is **not acked**, SQS redelivers after the visibility timeout |
| `IN_PROGRESS`, lease expired | Claimant crashed or hung past its lease | Claim **succeeds** (`ACQUIRED`) — this delivery reclaims it and runs the effect |
| `DONE` | Effect completed and recorded | Claim fails (`DUPLICATE_DONE`) — ack and drop, logged at INFO for audit |
| `FAILED` | A prior delivery hit a permanent failure | Claim fails (`DUPLICATE_FAILED`) — forwarded to the DLQ, then acked |

## What "exactly-once" means here — honestly

This gives exactly-once **recorded effect**, not exactly-once delivery — nothing built on top of SQS gives you that. There is a real crash window: if the process dies *after* the debit succeeds but *before* `markDone` commits, the key is still `IN_PROGRESS`. Once its lease expires, a redelivery will reclaim it and run the debit **again**.

The mitigation lives at the boundary, not in this service: `AccountDebitPort` implementations must pass `chargeId` through as the core-banking API's own idempotency key (see the javadoc on that interface). Most core-banking debit APIs accept one for exactly this reason. When that's true, the crash-window retry reaches the core-banking system a second time, and *it* is the one that recognizes the key and no-ops — this service's job is to make that retry rare and bounded (bounded by the lease duration), not to be the last line of defense on its own.

One more honest edge, by design rather than oversight: a debit that succeeds but whose *notification* subsequently fails does **not** roll back or retry the debit. Money already moved; that's the fact that matters, and it's what's recorded (`ChargeStatus.DEBITED_NOTIFICATION_FAILED`). Retrying the whole charge on a notification failure would risk a second debit to save a notification — the wrong trade every time in a banking context. A missed notification is an operational follow-up; a duplicate debit is an incident.

Finally: the idempotency key is the business `chargeId` from the billing system, **never** the SQS `messageId`. The messageId is a transport artifact — it's different on every redelivery and every producer retry, so keying on it would defeat deduplication entirely. `chargeId` identifies the business fact ("this charge is owed"), which is the granularity "don't do this twice" actually needs.

### Why `demo` resets state

An earlier version of `verify` compared the current run's debit log against a DynamoDB table that silently accumulated keys across every previous run. By the third run it failed with a phantom "duplicate debit" — the dedup itself was fine, the harness just wasn't hermetic, so an ever-growing table eventually looked like an ever-growing failure. The general lesson: a verification script that isn't scoped to its own run will eventually cry wolf, and a check that cries wolf gets deleted, not trusted. `make demo` resets first so the claim it makes is actually true. `infra` stays non-destructive on purpose, for when you want state to persist across runs — watching the 14-day TTL horizon actually expire, for instance.

A related, still-open oddity: under `mvn spring-boot:run`, Logback's file appender has been observed to silently stop writing to `app.log` partway through a run — the JVM keeps working correctly (DynamoDB ends up fully consistent), the file just stops receiving new bytes. Root cause isn't nailed down yet. Because of that, `demo`'s wait condition and `verify`'s pass/fail gate both poll DynamoDB directly rather than trusting the log; `verify` still cross-checks `app.log` as a secondary signal, but a shortfall there is a warning, not a failure, precisely because the log has been seen to under-report a run that DynamoDB confirms was correct.

## Why Spring Cloud AWS for the SQS side

The DynamoDB adapter talks to the SDK directly — full control over `ConditionExpression` matters there, and there's no listener lifecycle to manage. For SQS, this repo uses **Spring Cloud AWS's `@SqsListener`** rather than hand-rolling a polling loop on the raw SDK client:

- Manual-ack mode (`acknowledgementMode = MANUAL`) maps directly onto the four-way outcome above — ack, don't-ack, and forward-then-ack are all explicit, one-line decisions in the listener, with no implicit auto-ack to fight.
- Concurrency, polling, and shutdown are handled by the container; the adapter code is exactly what the hexagonal boundary says it should be — deserialize, delegate, map the outcome to an ack decision.
- It's the standard, actively maintained way to consume SQS in a Spring Boot app; a hand-rolled poller would be re-implementing the same lifecycle with more code and no more control where it matters (the DynamoDB write).

## Layout

```
domain/       framework-free: model (Charge, Money, ...), ports (interfaces), the claim→debit→notify→done service
application/  DTO<->domain mapping and the use-case entry point; owns the wire-format DTO
adapter/in/   SQS listener — deserialize, delegate, map outcome to ack/no-ack/DLQ. No business logic.
adapter/out/  DynamoDB idempotency store; fake core-banking debit + notification adapters
config/       Spring wiring, LocalStack-aware AWS client setup
```

The domain package has zero Spring or AWS imports — every dependency it needs is a port it defines and an adapter implements, so `ChargeRecoveryService` is testable with plain fakes and has no idea DynamoDB or SQS exist.

## Quickstart

Requires Docker, Java 21, Maven, and (optionally) `awslocal`.

```bash
make demo
```

`demo` is the whole proof in one command: it stops any app run already in progress, starts LocalStack, resets the `idempotency` table and both queues to a clean slate, builds and runs the app, sends 20 charges with ~30% resent under the same `chargeId` to simulate redelivery, and verifies every `chargeId` was debited exactly once. It's hermetic — **`make demo && make demo` passes back-to-back** — because it resets state before it ever sends a message, rather than assuming the table is already empty.

### Watch it live

In one terminal:

```bash
tail -f app.log
```

In a second terminal, drive the already-running app manually:

```bash
make send ARGS="--count 20 --duplicate-rate 0.3"
make verify
```

### Make targets

| Target | Does |
|---|---|
| `demo` | Full hermetic run: stop app → `up` → `reset` → `run` → send 20 charges (30% duplicated) → `verify` |
| `up` | Start LocalStack via docker-compose. Non-destructive — a no-op if it's already running |
| `infra` | Create the `idempotency` table and both queues **if missing**. Non-destructive, safe to re-run any time |
| `reset` | **Destructive** — drop and recreate the table, purge both queues, so the next run starts clean |
| `run` | Build the jar and start the app in the background, logging to `app.log` |
| `send` | Send `ChargeDueEvent`s; flags pass through via `ARGS`, e.g. `ARGS="--count 20 --duplicate-rate 0.3"` |
| `verify` | Scan the table and cross-check it against `app.log`; fails loudly if any `chargeId` was ever debited twice |
| `down` | Stop the app and tear down LocalStack |

```bash
make test     # unit + concurrency tests, no Docker needed
mvn verify    # adds the Testcontainers LocalStack integration test (needs Docker)
```

To send one specific charge by hand (e.g. to watch a single redelivery), or to reset infra without going through `make`:

```bash
./scripts/send-messages.sh --charge-id my-test-charge-1
./scripts/setup-infra.sh --reset
```

## Tests

- **Unit** (`ChargeRecoveryServiceTest`, fakes only, no Docker): duplicate-drop, in-flight-not-acked, expired-lease reclaim, permanent-failure → `FAILED`, and the notification-failure-doesn't-touch-the-debit case.
- **Concurrency**: 50 threads hit one `chargeId` simultaneously; exactly one debit runs.
- **Integration** (`ChargeRecoveryIT`, Testcontainers LocalStack, needs Docker — runs under `mvn verify`): the same message sent five times through real SQS into the real listener and a real DynamoDB table; asserts one debit and one `DONE` record.

---

MIT licensed. Questions or war stories: [LinkedIn](https://www.linkedin.com/in/indresh-gahoi-56185b29/)
