# Tomato Live — Architecture

One deployable Spring Boot service for a city doing 50,000 orders a day: ordering, payment
webhooks, asynchronous rider dispatch, live tracking and a grounded support assistant.

---

## 1. Overview

```mermaid
flowchart LR
    C["Customer app"] -->|"REST + SSE"| API
    R["Restaurant app"] -->|"REST"| API
    D["Rider app<br/>ping every 5 s"] -->|"REST"| API
    P["Payment provider"] -->|"signed webhook"| API

    subgraph APP["Tomato Live (single Spring Boot process)"]
        API["REST API<br/>auth · orders · riders · payments · tracking · support"]
        Q[("dispatch_jobs<br/>FOR UPDATE SKIP LOCKED")]
        W["DispatchWorker"]
        EX["OfferExpiryScheduler<br/>30 s TTL"]
        OFF["RiderOfflineScheduler<br/>60 s heartbeat"]
        OB["OutboxPublisher"]
        TR["Tracking hub<br/>SseEmitter per order"]
    end

    API -->|"READY: enqueue in same tx"| Q
    API -->|"orders, offers, reservations"| PG[(PostgreSQL)]
    API -->|"GEOADD + heartbeat"| RD[(Redis GEO)]
    W -->|"claim"| Q
    W -->|"GEOSEARCH nearest fresh riders"| RD
    W -->|"reserve seat + create offer"| PG
    EX --> PG
    OFF --> RD
    OFF -->|"mark offline"| PG
    OB -->|"poll outbox"| PG
    OB -->|"status events"| TR
    W -->|"location / eta"| TR
    TR -->|"text/event-stream"| C
    API -->|"tool calls"| GEM["Gemini API"]
```

| Store | Owns | Why |
|---|---|---|
| **PostgreSQL** | users, orders, offers, reservations, assignments, jobs, outbox, payment ledger | Authoritative for money and every concurrency invariant — row locks, partial unique indexes and a trigger live here |
| **Redis** | live positions (`GEO`) and heartbeats (`ZSET`) | High-frequency, ephemeral, O(log N) writes and one-command nearest-rider lookup. Losing Redis degrades dispatch until riders ping again; it never corrupts an order |

## 2. Modules

```
com.tomato
├── auth            users, BCrypt, JWT issue/verify
├── customer        customer profile
├── restaurant      restaurant profile, menu, incoming orders
├── rider           profile, location ping, Redis GEO store, offline detection
├── order           order entity, state machine, idempotent creation, read ports
├── dispatch        queue, worker, offers, reservations, assignments, scoring
├── payment         HMAC verification, webhook dedup ledger, settlement
├── tracking        SSE hub, ETA calculator, event listeners
├── support         Gemini client with tool calling, backend tools, delay classifier
├── ratelimit       token buckets and the rate-limit filter
├── evaluation      EVAL_MODE actor seeding
├── infrastructure  PostgresDispatchQueue · outbox · schedulers
├── config          security chain, OpenAPI, typed properties, async pool
└── common          errors, security utils, geo math
```

A module owns its tables; controllers never touch another module's repositories. Cross-module
calls go through narrow ports implemented by the owner — `OrderQueryPort` (order) is used by
dispatch, payment, tracking and support; `DispatchPort` (dispatch) is used by order.
`DispatchService` depends on `OrderAssignmentService`, not on `OrderService`, so the bean graph
stays acyclic and no `@Lazy` is needed.

## 3. Data model

```mermaid
erDiagram
    users ||--o| customers : profile
    users ||--o| restaurants : profile
    users ||--o| riders : profile
    restaurants ||--o{ menu_items : has
    customers ||--o{ orders : places
    restaurants ||--o{ orders : receives
    riders ||--o{ orders : delivers
    orders ||--|{ order_items : contains
    orders ||--o| payments : settled_by
    orders ||--o{ rider_reservations : holds_capacity
    riders ||--o{ rider_reservations : capacity_slot
    rider_reservations ||--o| rider_offers : offer
    orders ||--o{ rider_offers : offered_to
    orders ||--o{ assignments : assigned_via
    orders ||--o{ dispatch_jobs : queued
    riders ||--o| rider_locations : latest_snapshot
    users ||--o{ idempotency_keys : idempotency_key
    payment_events }o--|| orders : event_ledger
    outbox_events }o--|| orders : events
```

Invariants are enforced by the database, not just by Java:

| Invariant | Mechanism |
|---|---|
| One live offer per order | `ux_offers_pending_order ON rider_offers(order_id) WHERE status = 'PENDING'` |
| One live reservation per order | `ux_reservations_active_order`, plus `(rider_id, order_id)` unique while `ACTIVE` |
| Rider never over capacity | trigger `trg_rider_capacity` locks the rider row, counts `ACTIVE` reservations, raises at capacity |
| One active assignment per order | `ux_assignments_active_order ON assignments(order_id) WHERE status = 'ACTIVE'` |
| One non-terminal dispatch job per order | `ux_dispatch_jobs_active_order WHERE status IN ('QUEUED','RUNNING','WAITING_OFFER')` |
| Idempotency key unique per user | `UNIQUE (user_id, idem_key)` |
| One webhook delivery processed once | `payment_events.id` is the primary key (provider event id) |
| Total is consistent | `CHECK (total = subtotal + delivery_fee)`, computed server-side |

## 4. Order state machine

```mermaid
stateDiagram-v2
    [*] --> PLACED: POST /api/orders
    PLACED --> ACCEPTED: restaurant accepts, payment_status = PAID
    ACCEPTED --> READY: inserts dispatch job in same tx
    READY --> PICKED_UP: assigned rider
    PICKED_UP --> DELIVERED: assigned rider, fulfils reservation
    PLACED --> CANCELLED
    ACCEPTED --> CANCELLED
    READY --> CANCELLED
    DELIVERED --> [*]
    CANCELLED --> [*]
```

| Transition | Who | Rule |
|---|---|---|
| `PLACED → ACCEPTED` | owning restaurant, admin | requires `payment_status = PAID`, else `409 PAYMENT_REQUIRED` |
| `ACCEPTED → READY` | owning restaurant, admin | enqueues `dispatch_jobs` and an outbox event in the same transaction |
| `READY → PICKED_UP` | assigned rider, admin | `rider_id` must be set |
| `PICKED_UP → DELIVERED` | assigned rider, admin | fulfils the reservation, completes the assignment |
| `→ CANCELLED` | customer (PLACED/ACCEPTED), restaurant, admin (up to READY) | releases pending offer, reservation and assignment; closes the job |

`OrderService` takes `SELECT … FOR UPDATE` on the order before checking any of this. Repeating the
transition that already happened returns `200` with the current state; any other non-edge is
`409 INVALID_TRANSITION`.

## 5. Dispatch

```mermaid
sequenceDiagram
    autonumber
    participant Rest as Restaurant
    participant API as OrderService
    participant PG as PostgreSQL
    participant W as DispatchWorker
    participant RD as Redis GEO
    participant Rider

    Rest->>API: POST /api/orders/{id}/status {READY}
    API->>PG: lock order · set READY · INSERT dispatch_jobs ON CONFLICT DO NOTHING · outbox · COMMIT
    Note over API,PG: HTTP returns immediately — matching never runs on the request thread
    API--)W: after commit → coalesced immediate poll (100 ms scheduled poll stays as safety net)

    W->>PG: claim jobs: SELECT … WHERE QUEUED AND run_after <= now() FOR UPDATE SKIP LOCKED
    W->>RD: GEOSEARCH BYRADIUS ASC WITHDIST COUNT 50
    RD-->>W: candidates by distance
    W->>RD: heartbeat ZSCORE per candidate (drop > 60 s old)
    loop nearest first, skipping riders already offered this order
        W->>PG: BEGIN · lock rider FOR UPDATE · count ACTIVE reservations · INSERT reservation + offer (30 s) · job → WAITING_OFFER · COMMIT
        Note over W: unique index or trigger violation → rollback, try next candidate
    end

    Rider->>API: GET /api/riders/{id}/offers
    Rider->>API: POST …/offers/{offerId}/accept
    API->>PG: lock offer · PENDING and expires_at > now()?
    alt expired
        API->>PG: offer EXPIRED, reservation RELEASED, job QUEUED(now)
        API-->>Rider: 409 OFFER_EXPIRED
    else valid
        API->>PG: offer ACCEPTED · INSERT assignment · lock order, set rider_id · job COMPLETED
        API-->>Rider: 200 {status: ACCEPTED, assignment_id}
    end
```

- **Expiry / decline** — `OfferExpiryScheduler` (1 s tick) and a decline both release the
  reservation and put the job back to `QUEUED` with `run_after = now`, then wake the worker.
- **Next rider** — the processor skips riders who already had an offer for that order. If nobody
  can be reserved, the job is retried with a 3 s backoff up to 30 attempts, then `FAILED` plus a
  `DISPATCH_FAILED` outbox event.
- **Crash recovery** — a claimed job is `RUNNING` with a 15 s `locked_until` lease; when the lease
  expires the next claim steals it.

## 6. Payments, tracking and AI

**Payments.** `POST /api/payments/webhook` carries `X-Signature: t=<unix>,v1=<hex>` where the HMAC
is over `t + "." + rawBody`. The verifier rejects a missing/invalid signature or a timestamp older
than 300 s before touching the database. Inside one transaction the provider event id is inserted
into `payment_events` (primary key → a replay is a `duplicate`), then `markPaid` locks the order
and checks the amount. Responses: `processed`, `duplicate`, `ignored` (with `reason`).

**Tracking.** `GET /api/orders/{id}/track` checks ownership, registers an `SseEmitter` in the
per-order channel and immediately sends a full `snapshot`. After each rider ping the hub sends
`location` and `eta` events (throttled to one per order per second); outbox events become `status`
events. `DELIVERED` / `CANCELLED` send a final event and close the stream. Heartbeat comment every
15 s; the emitter is removed on completion, timeout, error or failed write. ETA is straight-line
haversine distance ÷ 6.5 m/s plus a pickup buffer, and every payload carries
`"method": "straight_line_distance/assumed_speed"` — it is not road routing.

**Support.** `POST /api/support/ask` authorises the caller against the order, then calls Gemini
`generateContent` with four tool declarations: `getOrderDetails`, `getRiderLocation`,
`calculateETA`, `getDelayReason`. Tool calls are bound to the authorised order (a different
`order_id` argument is ignored). Model turns are echoed verbatim so `thoughtSignature` survives;
max 4 tool rounds, 12 s per call, 20 s total budget, one retry on 429/5xx. Any failure, or a
missing key, falls back to a deterministic answer assembled from the same tools. Every answer
reports `source: "gemini" | "fallback"` and `tools_used`.

Delay classification is rule-based so ops gets stable labels:

| Label | Rule (first match) |
|---|---|
| `PAYMENT_DELAY` | payment still pending after 60 s |
| `RESTAURANT_DELAY` | not accepted within 120 s, or acceptance took > 180 s, or ACCEPTED→READY took > 30 min |
| `RIDER_UNAVAILABLE` | READY with no rider for more than 30 s |
| `TRAFFIC_DELAY` | PICKED_UP and riding longer than ETA + 300 s |
| `UNKNOWN` | none of the above |

## 7. Concurrency

| Risk | Application mechanism | Database backstop |
|---|---|---|
| Two workers dispatch the same job | `SKIP LOCKED` claim + `RUNNING` lease | partial unique index on active jobs |
| Two riders offered the same order | checked under lock before insert | `ux_offers_pending_order` |
| Two accepts create two assignments | `FOR UPDATE` on the offer serialises accepts; order row locked in `assignRider` | `ux_assignments_active_order` |
| Rider over capacity | `SELECT rider FOR UPDATE`, then count `ACTIVE` reservations | trigger `trg_rider_capacity` |
| Late accept of an expired offer | expiry checked inside the lock against the DB clock | — |
| Worker crash mid-job | lease expires, another poll re-claims | `attempts` cap → `FAILED` |
| Duplicate idempotent order / webhook | key unique per user; event id PK | unique constraints |

**Lock order** (to keep deadlocks rare): accept takes *offer → order*; offer creation takes
*rider → reservation → offer → job*. Cancellation takes the order first, the one path that
inverts the pair; the rare deadlock surfaces as a retryable `409 CONCURRENT_MODIFICATION`.

**Why not in-memory locks.** `synchronized` and `ConcurrentHashMap` only coordinate threads in
one JVM. These invariants live in PostgreSQL so they hold with many worker threads, many app
instances and a SQL console all acting at once.

**Why it is fast.** The worker wakes after a READY commit instead of waiting for a poll tick.
A ping is one Redis pipeline (`GEOADD` + heartbeat `ZADD` + snapshot-slot `SET NX EX`); the durable
`rider_locations` snapshot is throttled to one write per rider per 30 s. The offer poll and the
location update are one SQL statement each (`findOpenOffersForOwner`, ownership-checked update).
Offline detection is one `ZRANGEBYSCORE` every 5 s. Hot lookup columns have indexes
(`V2__hot_path_indexes.sql`). Measured on the 2× run: READY → first offer **P50 ~30 ms** on a quiet
host; the rider-accept number adds the simulated client's 250–650 ms poll interval.

The three questions worth knowing cold:

1. **Double assignment?** One PENDING offer per order (partial unique index); the accept path is
   the only place an assignment is created, under the offer's row lock; a second ACTIVE assignment
   is rejected by a unique index, and `assignRider` refuses when `rider_id` is already set while
   holding the order lock.
2. **Accept after timeout?** The accept transaction locks the offer, compares `expires_at` to the
   database clock and, if past, commits the expiry (offer EXPIRED, reservation RELEASED, job
   QUEUED) before returning `409 OFFER_EXPIRED`. The seat is already free.
3. **Do location writes scale?** Redis-only hot path, throttled Postgres snapshot, scan-free
   offline detection, one `GEOSEARCH` for nearest riders.

## 8. Batching and surge scoring

Both bonuses are pure functions in `dispatch/DispatchScorer` applied to the candidate list after
the GEOSEARCH and before the atomic reservation. They change *who is tried first*, never the
invariants.

| Rule | Effect |
|---|---|
| Surge factor | `clamp(waiting READY orders in the pickup cell ÷ fresh riders in the 1.1 km zone, 1, 3)` — stored on the offer as `surge_multiplier` |
| Radius widening | `base × (1 + min(1, (surge − 1) / 2))` — up to 2× the radius while surging |
| In-zone preference | riders inside a surging zone score `distance ÷ surge` |
| Batching | a rider with exactly one ACTIVE assignment, capacity ≥ 2 and within 1.5 km of the new pickup scores `distance × 0.5`; the offer carries `batch_with_order_id`, and on accept both assignments share a `batch_id` |
| Route view | `GET /api/riders/{id}/route` orders the stops greedily from the rider's position, pickup before drop-off (2 stops, or 4 for a batch) |

A batch is still two orders that each passed the same capacity reservation; a full rider never
gets a third.

## 9. Failure recovery

| Failure | Behaviour |
|---|---|
| API dies after commit | order, job, reservation and outbox row were committed in one transaction — restart resumes polling |
| Worker dies holding a job | lease (`locked_until = now + 15 s`) expires and the next claim steals it; `attempts` bounds retries |
| Redis restarts or flushes | riders drop out of GEO and are marked offline; they reappear on their next ping (≤ 5 s). Orders are unaffected |
| Expiry scheduler delayed | the accept path enforces expiry itself, so late acceptance is impossible anyway |
| Outbox publisher down | rows stay `PENDING`; SSE clients still get full state in the next snapshot |
| Gemini down / slow / no key | deterministic fallback from the same tools, `source: "fallback"` |
| Payment provider retries | same event id → `duplicate`; an already-paid order → `duplicate` without reprocessing |

Outbox consumers are at-least-once; tracking events are idempotent because every `status` event is
a full snapshot read from the database.

## 10. Trade-offs and limits

| Decision | Alternative | Why |
|---|---|---|
| Postgres table + `SKIP LOCKED` | Kafka / SQS | enqueue commits atomically with READY; zero extra infrastructure; 50k orders/day is ~0.6 orders/s |
| Reservation rows | counter column | auditable, releases cleanly on decline/expiry; no drifting counter |
| SSE | WebSocket | one-way push over plain HTTP, built-in reconnect, no upgrade handling |
| Rule-based delay labels | LLM classification | reproducible and testable; the model only narrates |
| Straight-line ETA | routing API | free-tier constraint, and the method is stated in every payload |
| In-process SSE hub | Redis pub/sub relay | the service runs as one instance; horizontal scaling would move the hub behind pub/sub |
| Shared test database with per-class city offsets | DB reset per test | fast suite; rider GEO sets never collide between test classes |

Known limits: single instance (SSE hub and rate-limit buckets are in-process); no refresh tokens
or revocation; offer retries stop after ~90 s; surge supply is approximated by fresh riders in the
zone and precise capacity is enforced at reservation time; single currency (INR).
