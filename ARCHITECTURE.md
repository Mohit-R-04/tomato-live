# Tomato Live — Architecture

> Order dispatch and live tracking backend for one city at 50,000 orders/day.
> One deployable Spring Boot 3 application organised as a **modular monolith**.

---

## 1. System overview

```mermaid
flowchart LR
    C[Customer app] -->|REST + SSE| API
    R[Restaurant app] -->|REST| API
    D[Rider app<br/>ping every 5 s] -->|REST| API
    P[Payment provider] -->|signed webhook| API

    subgraph APP["Tomato Live (single Spring Boot process)"]
        API[REST API<br/>Auth · Orders · Restaurants · Riders · Payments · Tracking · Support · Eval]
        Q[[PostgreSQL dispatch_jobs<br/>FOR UPDATE SKIP LOCKED]]
        W[DispatchWorker pool<br/>claims jobs, offers riders]
        EX[OfferExpiryScheduler<br/>30 s TTL sweep]
        OFF[RiderOfflineScheduler<br/>60 s heartbeat sweep]
        OB[OutboxPublisher<br/>fan-out of domain events]
        TR[Tracking hub<br/>SseEmitter per order]
    end

    API -->|order READY: enqueue in same tx| Q
    API -->|write order / reservation / offer| PG[(PostgreSQL<br/>source of truth)]
    API -->|GEOADD + heartbeat ZADD| RD[(Redis<br/>live rider GEO)]
    W -->|claim jobs| Q
    W -->|GEOSEARCH nearest fresh riders| RD
    W -->|reserve capacity + create offer| PG
    EX -->|expire offers, release reservations| PG
    OFF -->|remove stale riders| RD
    OFF -->|mark offline| PG
    OB -->|poll outbox| PG
    OB -->|status/ETA push| TR
    W -->|location/ETA push| TR
    TR -->|text/event-stream| C
    API -->|tool calls| GEM[Gemini API<br/>function calling]
```

Two stores with clearly separated jobs:

| Store | Owns | Why |
|---|---|---|
| **PostgreSQL** | users, orders, offers, reservations, assignments, dispatch jobs, outbox, payment ledger | Authoritative for money and for every concurrency invariant. Row locks, partial unique indexes and a trigger live here. |
| **Redis** | live rider positions (`GEO`) and last-heartbeat timestamps (`ZSET`) | High-frequency, ephemeral, O(log N) writes and a single-command nearest-rider query. Losing Redis degrades dispatch (riders go dark until their next ping) but never corrupts an order. |

---

## 2. Module architecture

```
com.tomato
├── config          security (JWT filter chain), OpenAPI, typed properties, async pool, correlation-id filter
├── auth            users, BCrypt, JWT issue/verify, registration + login
├── customer        customer profile (thin)
├── restaurant      restaurant profile, menu items, incoming order listing
├── rider           rider profile, location ping, Redis GEO store, offline detection
├── order           order entity, state machine, idempotent creation, read models (OrderQueryPort)
├── dispatch        dispatch queue, worker, offer lifecycle, reservations, assignments
├── payment         HMAC verification, webhook dedup ledger, settlement
├── tracking        SSE hub, ETA calculator, event listeners
├── support         Gemini client with tool calling, backend tools, delay classifier
├── evaluation      EVAL_MODE actor seeding + load test
├── infrastructure  queue/ PostgresDispatchQueue · outbox/ OutboxService + OutboxPublisher · scheduler/
└── common          errors, security utils, geo math
```

### Module ownership rules

* A module owns its tables. No controller touches a repository outside its module.
* Cross-module access goes through narrow **ports** (interfaces) implemented by the owning module:

| Port | Owner | Implemented by | Used by |
|---|---|---|---|
| `OrderQueryPort` | order | `OrderAssignmentService` | dispatch, payment, tracking, support |
| `OrderPaymentPort` → `markPaid` (on `OrderQueryPort`) | order | `OrderAssignmentService` | payment |
| `DispatchPort` | order | `DispatchService` | order |
| `RiderService`, `RestaurantService`, `CustomerService` | rider / restaurant / customer | themselves | order, dispatch, tracking, support |

```
OrderService ──► DispatchPort (DispatchService)
                     │
                     ▼
               OrderQueryPort (OrderAssignmentService) ──► OrderRepository
```
`DispatchService` depends on `OrderAssignmentService`, not on `OrderService`, so the bean graph stays acyclic (no `@Lazy`, no field injection).

### Key dependency direction

```
controllers ─► module services ─► ports ─► other module services ─► repositories ─► PostgreSQL
                       └─► Redis GEO store (rider only)
```

---

## 3. Database model

```mermaid
erDiagram
    users ||--o| customers : "profile"
    users ||--o| restaurants : "profile"
    users ||--o| riders : "profile"
    restaurants ||--o{ menu_items : has
    customers ||--o{ orders : places
    restaurants ||--o{ orders : receives
    riders ||--o{ orders : delivers
    orders ||--|{ order_items : contains
    orders ||--o| payments : "settled by"
    orders ||--o{ rider_reservations : "holds capacity"
    riders ||--o{ rider_reservations : "capacity slot"
    rider_reservations ||--o| rider_offers : "offer"
    orders ||--o{ rider_offers : "offered to"
    orders ||--o{ assignments : "assigned via"
    orders ||--o{ dispatch_jobs : "queued"
    riders ||--o| rider_locations : "latest snapshot"
    users ||--o{ idempotency_keys : "Idempotency-Key"
    payment_events }o--|| orders : "event ledger"
    outbox_events }o--|| orders : "events"
```

### Invariants enforced by the database (not just by code)

| Invariant | Mechanism |
|---|---|
| One live offer per order | `UNIQUE INDEX ux_offers_pending_order ON rider_offers(order_id) WHERE status = 'PENDING'` |
| One live reservation per order | `UNIQUE INDEX ux_reservations_active_order ON rider_reservations(order_id) WHERE status = 'ACTIVE'` |
| No duplicate rider↔order reservation | `UNIQUE INDEX ux_reservations_active_rider_order ON rider_reservations(rider_id, order_id) WHERE status = 'ACTIVE'` |
| Rider never over capacity | Trigger `trg_rider_capacity` locks the `riders` row, counts `ACTIVE` reservations, raises `check_violation` at `capacity` |
| One active assignment per order | `UNIQUE INDEX ux_assignments_active_order ON assignments(order_id) WHERE status = 'ACTIVE'` |
| One non-terminal dispatch job per order | `UNIQUE INDEX ux_dispatch_jobs_active_order ON dispatch_jobs(order_id) WHERE status IN ('QUEUED','RUNNING','WAITING_OFFER')` |
| Idempotency key unique per user | `UNIQUE (user_id, idem_key)` |
| One webhook delivery processed once | `payment_events.id` is the primary key (provider event id) |
| One payment row per order | `payments.order_id UNIQUE` |
| Total is consistent | `CHECK (total = subtotal + delivery_fee)` and totals computed server-side |
| Email unique | `UNIQUE INDEX ux_users_email ON users(lower(email))` |
| State values valid | `CHECK` constraints on every status column |

---

## 4. Order state machine

```mermaid
stateDiagram-v2
    [*] --> PLACED: POST /api/orders (Idempotency-Key)
    PLACED --> ACCEPTED: restaurant accepts — requires payment_status = PAID
    ACCEPTED --> READY: restaurant finishes — enqueues dispatch job in same tx
    READY --> PICKED_UP: assigned rider
    PICKED_UP --> DELIVERED: assigned rider — fulfils reservation
    PLACED --> CANCELLED: customer / restaurant / admin
    ACCEPTED --> CANCELLED: customer / restaurant / admin
    READY --> CANCELLED: restaurant / admin — releases offers & reservations
    DELIVERED --> [*]
    CANCELLED --> [*]
```

Rules enforced in `OrderService` (with the row locked `SELECT … FOR UPDATE`):

| Transition | Who | Preconditions |
|---|---|---|
| `PLACED → ACCEPTED` | owning restaurant, admin | `payment_status = PAID` (else `409 PAYMENT_REQUIRED`) |
| `ACCEPTED → READY` | owning restaurant, admin | must have been accepted; inserts `dispatch_jobs` row **in the same transaction** |
| `READY → PICKED_UP` | the rider assigned to the order, admin | `rider_id` set |
| `PICKED_UP → DELIVERED` | the assigned rider, admin | fulfils `rider_reservations`, completes `assignments` |
| `* → CANCELLED` | customer (PLACED/ACCEPTED only), restaurant (up to READY), admin (up to READY) | releases any pending offer/reservation/assignment and closes the job |
| anything else | – | `409 INVALID_TRANSITION` |

Repeating the transition that already happened returns `200` with the current state (idempotent); every other non-edge is rejected.

---

## 5. Dispatch sequence

```mermaid
sequenceDiagram
    autonumber
    participant Rest as Restaurant app
    participant API as OrderService
    participant PG as PostgreSQL
    participant W as DispatchWorker
    participant RD as Redis GEO
    participant Rider as Rider app

    Rest->>API: POST /api/orders/{id}/status {READY}
    API->>PG: BEGIN; lock order row; set READY; INSERT dispatch_jobs ... ON CONFLICT DO NOTHING; outbox ORDER_STATUS_CHANGED; COMMIT
    Note over API,PG: HTTP request returns immediately. No matching in the request thread.
    API--)W: afterCommit DispatchWakeupEvent → immediate poll (executor thread, coalesced)
    Note over W: the 100 ms scheduled poll stays as the safety net (crash recovery, other instances)

    loop every 40–100 ms
        W->>PG: UPDATE dispatch_jobs SET RUNNING ... WHERE id IN (SELECT ... WHERE QUEUED AND run_after <= now() FOR UPDATE SKIP LOCKED LIMIT 16) RETURNING id
    end

    W->>PG: load order + restaurant location
    W->>RD: GEOSEARCH FROMLONLAT lng lat BYRADIUS 5 km ASC WITHDIST COUNT 50
    RD-->>W: candidates ordered by distance
    W->>RD: ZSCORE heartbeat for each candidate (drop > 60 s old)
    loop nearest first, skipping riders already offered this order
        W->>PG: BEGIN; SELECT rider FOR UPDATE; check active reservations < capacity
        W->>PG: check no PENDING offer for order; INSERT reservation ACTIVE (trigger re-checks capacity); INSERT offer PENDING expires_at=now+30s; job → WAITING_OFFER(run_after=expires_at); outbox OFFER_CREATED; COMMIT
        Note over W: unique index or trigger violation → rollback, try next candidate
    end

    Rider->>API: GET /api/riders/{id}/offers
    API-->>Rider: [offer_id, order_id]
    Rider->>API: POST /api/riders/{id}/offers/{offerId}/accept
    API->>PG: BEGIN; SELECT offer FOR UPDATE; status=PENDING? expires_at > now()?
    alt expired
        API->>PG: offer→EXPIRED, reservation→RELEASED, job→QUEUED(now); COMMIT
        API-->>Rider: 409 OFFER_EXPIRED
    else valid
        API->>PG: offer→ACCEPTED; INSERT assignment (unique active); lock order, set rider_id (unique active); job→COMPLETED; outbox OFFER_ACCEPTED; COMMIT
        API-->>Rider: 200 {status: ACCEPTED, assignment_id}
    end

    Note over W,Rider: if nobody accepts in 30 s, OfferExpiryScheduler expires the offer,<br/>releases the reservation and re-queues the job → next-nearest rider.
```

### Why the next rider is always tried
* `OfferExpiryScheduler` (1 s tick) and any rejected/declined offer both set the job back to `QUEUED` with `run_after = now`.
* The processor excludes riders that already received an offer for that order (`EXISTS` on `rider_offers`).
* If no candidate can be reserved, the job is re-queued with a 3 s backoff until `max_attempts` (30) → `FAILED` + `DISPATCH_FAILED` outbox event (visible to ops).

---

## 6. Payment workflow

```mermaid
sequenceDiagram
    participant Prov as Payment provider
    participant PC as PaymentController
    participant V as WebhookSignatureVerifier
    participant PS as PaymentService
    participant PG as PostgreSQL
    participant OS as OrderService (port)

    Prov->>PC: POST /api/payments/webhook<br/>X-Signature: t=...,v1=hex(HMAC-SHA256(secret, "t.rawBody"))
    PC->>V: verify(secret, header, rawBody, now, tolerance=300 s)
    Note over V: parse t & v1; reject if |now-t|>300;<br/>compute HMAC over t+"."+rawBody; constant-time compare
    alt invalid / stale
        PC-->>Prov: 401 INVALID_SIGNATURE | SIGNATURE_EXPIRED (no DB writes)
    end
    PC->>PS: handle(rawBody)
    PS->>PG: BEGIN; INSERT payment_events(id=event.id, ...) — PK conflict ⇒ duplicate
    alt first delivery
        PS->>OS: markPaid(orderId, amount, eventId)  [FOR UPDATE on order]
        alt amount matches & not yet paid
            OS->>PG: payment_status=PAID, payments(SUCCEEDED), outbox PAYMENT_SUCCEEDED
            PS-->>Prov: 200 {status: "processed"}
        else mismatch
            PS-->>Prov: 200 {status: "ignored", reason: "amount_mismatch"}
        else already paid / unknown / cancelled
            PS-->>Prov: 200 {status: "duplicate" | "ignored"}
        end
    else duplicate event id
        PS-->>Prov: 200 {status: "duplicate"}
    end
```

* **Replay of the same event id** hits the `payment_events` primary key → `duplicate`, nothing reprocessed.
* **Forged / tampered / stale** requests fail before any database write.
* Order acceptance (`PLACED → ACCEPTED`) is gated on `payment_status = PAID`.

---

## 7. Tracking workflow

```mermaid
sequenceDiagram
    participant C as Customer
    participant TC as TrackingController
    participant TS as TrackingService (hub)
    participant PG as OrderQueryPort
    participant RD as RiderService/Redis
    participant OB as OutboxPublisher
    participant RD2 as Rider ping

    C->>TC: GET /api/orders/{id}/track (Accept: text/event-stream, Bearer JWT)
    TC->>TS: subscribe(orderId, principal)
    TS->>PG: getView(orderId)  (404 if missing)
    TS->>TS: ownership check (customer owns order, or admin)
    TS-->>C: event: snapshot  id:1   (status, rider_id, eta_seconds, eta_method, rider_location?, timestamps)
    Note over TS: emitter registered in per-order channel; heartbeat comment every 15 s

    RD2->>TS: RiderMovedEvent (after each ping)
    TS->>PG: activeByRider(riderId) → orders with subscribers
    TS-->>C: event: location id:n  {lat,lng,at,distance_remaining_meters,eta_seconds}
    TS-->>C: event: eta      id:n  {eta_seconds, distance_remaining_meters, method}
    Note over TS: throttled to one location broadcast per order per second

    OB->>TS: OutboxEventPublished (ORDER_STATUS_CHANGED / ORDER_ASSIGNED / PAYMENT_SUCCEEDED …)
    TS-->>C: event: status   id:n  (full state snapshot)
    Note over TS: DELIVERED / CANCELLED → final event then emitter.complete()
```

* **Initial ETA** is computed for the snapshot even before a rider exists: straight-line restaurant→drop-off distance ÷ assumed speed (6.5 m/s) + pickup buffer.
* **ETA method is always reported** (`straight_line_distance/assumed_speed`) and the payload note says it is *not road routing*. No routing provider is integrated and none is claimed.
* **Reconnect**: every connection immediately receives a full `snapshot`; `Last-Event-ID` is accepted and ignored because state is re-sent in full. Event ids are monotonic per order.
* **Cleanup**: `onCompletion` / `onTimeout` / `onError` remove the emitter; a failed write removes it; empty channels are dropped from the map.

---

## 8. AI support architecture

```mermaid
flowchart TD
    Q[POST /api/support/ask<br/>order_id + question] --> A[authorize: customer/restaurant/rider on that order, or admin]
    A --> DC[DelayClassifier.classify<br/>deterministic, from timestamps]
    DC --> P[(orders.delay_reason)]
    A --> G{GEMINI_API_KEY set?}
    G -- yes --> M[Gemini generateContent<br/>system prompt + tool declarations]
    M -->|functionCall| T[Tool dispatcher]
    T --> T1[getOrderDetails]
    T --> T2[getRiderLocation]
    T --> T3[calculateETA]
    T --> T4[getDelayReason]
    T1 & T2 & T3 & T4 -->|functionResponse| M
    M -->|text| R[SupportAnswer source=gemini, tools_used]
    G -- no / error / timeout --> F[Deterministic grounded fallback<br/>assembled from the same four tools]
    F --> R2[SupportAnswer source=fallback, tools_used]
```

* The model never has database access; it can only ask for the four tools, each of which reads the order store, Redis-backed location or the ETA calculator.
* Tool failures are returned to the model as `{"error": ...}` so it can say the data is unavailable instead of guessing.
* Timeouts: 12 s connect + read (configurable `GEMINI_TIMEOUT_MS`); max 4 tool rounds; any transport error, unusable response or missing key falls back to the deterministic answer.
* **Delay classification** is rule-based (not LLM-based) so ops gets stable labels:

| Label | Rule (checked in order) |
|---|---|
| `PAYMENT_DELAY` | `payment_status = PENDING` and order age > 60 s |
| `RESTAURANT_DELAY` | `PLACED` without acceptance > 120 s; or accept took > 180 s; or ACCEPTED→READY took > 30 min (while still with restaurant) |
| `RIDER_UNAVAILABLE` | `READY` with no rider for > 30 s |
| `TRAFFIC_DELAY` | `PICKED_UP` and riding time > recorded ETA + 300 s |
| `UNKNOWN` | none of the above (includes delivered / cancelled) |

---

## 9. Concurrency strategy

### 9.1 The invariants and where each one is enforced

| Risk | Application mechanism | Database backstop |
|---|---|---|
| Two workers dispatch the same job | `FOR UPDATE SKIP LOCKED` claim + `status = 'RUNNING'` lease | partial unique index on active jobs |
| Two riders offered the same order | checked under lock before insert | `ux_offers_pending_order` |
| Two accepts create two assignments | `SELECT … FOR UPDATE` on the offer serialises accepts; order row locked in `assignRider` | `ux_assignments_active_order` |
| Rider over capacity | `SELECT rider FOR UPDATE` then count `ACTIVE` reservations | trigger `trg_rider_capacity` (locks rider row again, counts, raises) |
| Duplicate reservations for same order | single insert per order per round | `ux_reservations_active_order` + `(rider_id, order_id)` unique |
| Late accept of an expired offer | expiry checked **inside the lock** against DB clock; expiry is committed then 409 returned | — |
| Lost/duplicated dispatch job | `ON CONFLICT DO NOTHING` enqueue inside READY transaction | `ux_dispatch_jobs_active_order` |
| Worker crash mid-job | lease (`locked_until`) expires → another poll re-claims | `attempts` cap → `FAILED` |
| Duplicate idempotent order | unique `(user_id, idem_key)`; loser re-reads winner's row | unique constraint |
| Duplicate webhook | `payment_events` PK | PK |

### 9.2 Lock ordering (deadlock avoidance)

```
offer (FOR UPDATE) → assignment insert → order (FOR UPDATE) → job update
rider (FOR UPDATE) → reservation insert → offer insert → job update
```
Accept takes the offer first, then the order. Offer creation takes the rider first, then rows for that order. Cancel takes the order first (in `OrderService`), then touches pending offers — the only path that inverts the order/offer order; PostgreSQL detects the rare deadlock and the API surfaces `409 CONCURRENT_MODIFICATION` (retryable).

### 9.3 Why not in-memory locks
`synchronized`, `ReentrantLock` and `ConcurrentHashMap` locks only coordinate threads inside one JVM. The invariants above live in PostgreSQL so they hold with many worker threads, many application instances, and a manual SQL client all acting at once.

### 9.4 Latency path (what happens between READY and an offer)

| Step | Mechanism | Cost |
|---|---|---|
| READY commit → worker wake-up | `AfterCommit` publishes `DispatchWakeupEvent`; `DispatchWorker` schedules a coalesced `poll()` on the dispatch executor (never on the HTTP thread). The 100 ms `@Scheduled` poll is only a safety net. | ~1–5 ms |
| Claim + candidate scan | `FOR UPDATE SKIP LOCKED` claim, `GEOSEARCH`, heartbeat `ZSCORE`s, one restaurant read | a few ms |
| Reserve + offer | one short transaction: rider row lock, count ACTIVE reservations, insert reservation + offer, park job, outbox row | a few ms |
| Decline / expiry → next rider | `requeue` + `DispatchWakeupEvent` after commit → next candidate is tried immediately instead of on the next tick | ~1–5 ms |
| Rider ping | `GEOADD` + `ZADD` + snapshot-slot `SET NX EX` in **one Redis pipeline** (one round trip instead of three); throttled single-statement `INSERT … ON CONFLICT` snapshot | 1 Redis RTT |
| Rider offers poll | one SQL statement proves ownership and returns open offers (`findOpenOffersForOwner`) | 1 SQL |
| Lookups across offer/reservation/assignment history | Flyway `V2__hot_path_indexes.sql` adds full indexes on `order_id` columns | index scan |

Measured in the 2× simulation (200 riders / 600 orders / 120 s): on quiet-host runs **READY → first offer row P50 28–33 ms** and READY → rider accepted P50 278–326 ms. The latest committed run (`docs/load-simulation-results-2x.json`) was taken while the shared laptop had load average 43, so its P50s are 379 ms / 795 ms — same code, same invariants (600/600 assigned, 0 violations) (the remainder is the simulated rider client's offer-poll interval, 250–650 ms).

### 9.5 Location write scalability (50k orders/day)
* Each ping = `GEOADD` + `ZADD` in Redis → O(log N), measured in microseconds. 200 active riders × 1 ping / 5 s ≈ 40 writes/s.
* The durable `rider_locations` snapshot is throttled per rider via `SET NX EX 30` → at most one row write per rider per 30 s (≈ 7 writes/s instead of 40).
* Offline detection is one `ZRANGEBYSCORE` over heartbeat scores every 5 s (≤ 200 ids), removing stale members from the GEO set and the ZSET — no table scans.
* Nearest-rider lookup is a single `GEOSEARCH … BYRADIUS ASC WITHDIST WITHCOORD` returning ≤ 50 candidates.
* `orders` is indexed on `(customer_id, created_at)`, `(restaurant_id, status)`, `(rider_id, status)`; `rider_reservations` has a partial index on ACTIVE rows; `rider_offers` on `(rider_id, status)` and pending expiry.

### 9.6 The three walkthrough questions
1. **How do you prevent double assignment?** Only one PENDING offer per order exists (partial unique index). Only the accepting path creates an `assignment`, under a row lock on the offer, and a second ACTIVE assignment for the same order is rejected by a unique index; `assignRider` also refuses when `rider_id` is already set while holding the order row lock.
2. **What happens when a rider accepts after the timeout?** The accept transaction locks the offer, compares `expires_at` with the database clock, sees it is past. If the expiry sweeper hasn't run yet, the accept itself commits the expiry (offer → EXPIRED, reservation → RELEASED, job → QUEUED), then returns `409 OFFER_EXPIRED`. The reservation is already free and the order moves to the next rider.
3. **How do location writes scale?** Redis-only hot path (GEOADD + ZADD per ping), throttled Postgres snapshot, offline detection without scans, nearest-rider query as a single GEOSEARCH.

---

### 9.7 Bonus: candidate scoring — batching and surge

Both bonuses are pure functions in `dispatch/DispatchScorer`, applied to the candidate list of each dispatch job **after** the GEOSEARCH and **before** the atomic reservation attempt. They change *which rider is tried first*, never the invariants (capacity, single active assignment, single pending offer).

```mermaid
flowchart LR
    A[GEOSEARCH around restaurant] --> B{surge enabled?}
    B -- yes --> C[waiting READY orders in 0.01° cell ÷ fresh riders in 1.1 km]
    C --> D[surge = clamp ratio 1..3<br/>radius widened up to 2×]
    D --> E[re-scan if widened]
    B -- no --> F[score = distance]
    E --> F
    F --> G{batch-eligible?<br/>1 active assignment, capacity ≥ 2,<br/>≤ 1.5 km from pickup}
    G -- yes --> H[score × 0.5, batch_with_order_id = held order]
    G -- no --> I[score unchanged]
    H --> J[sort ascending → tryCreateOffer ...]
    I --> J
```

| Rule | Effect |
|---|---|
| Surge factor | `clamp(waiting READY orders in the pickup cell ÷ fresh riders in the 1.1 km zone, 1, 3)`, rounded to 2 dp. Recorded on the offer (`rider_offers.surge_multiplier`). |
| Radius widening | `base × (1 + min(1, (surge − 1) / 2))` — up to 2× the base radius while surging. |
| In-zone preference | Riders inside the surging zone get `distance ÷ surge`; riders outside keep raw distance. |
| Batching | A rider holding exactly one ACTIVE assignment with spare capacity (`capacity ≥ 2`) and within 1.5 km of the new pickup gets `score × 0.5` and the offer carries `batch_with_order_id`. On accept both assignments share one `batch_id`. |
| Capacity for batches | Unchanged: the second order goes through the same `SELECT … FOR UPDATE` + ACTIVE-reservation count + DB trigger. A full rider is never offered a third order. |
| Route view | `GET /api/riders/{id}/route` builds the greedy stop list (PICKUP before DROPOFF per order) from the rider's live position — one order (2 stops) or a batch (4 stops). |

---

## 10. Failure recovery

| Failure | Behaviour |
|---|---|
| API process dies after commit | Everything durable is in Postgres (order, job, outbox row committed atomically). Restart resumes polling. |
| Worker dies while holding a job | Job stays `RUNNING` with `locked_until = now + 15 s`. After the lease expires the next claim query steals it (`status='RUNNING' AND locked_until < now()`). `attempts` bounds the retries; exhausted jobs become `FAILED`. |
| Worker dies after reserving capacity but before creating offer | Reservation, offer and job state are written in one transaction; either all exist or none. |
| Redis restart / flush | Riders disappear from GEO; the offline sweeper marks them offline; they re-appear on their next ping (≤ 5 s). Orders, offers and assignments are unaffected. |
| Offer expiration sweep delayed | Accept path enforces expiry itself, so no late acceptance is possible even if the scheduler is down. |
| Outbox publisher down | Outbox rows stay `PENDING`; nothing is lost. SSE clients still get the correct state on (re)connect through the snapshot. |
| Gemini down / slow / no key | 12 s timeout then deterministic fallback built from the same tool outputs (`source: "fallback"`). |
| Payment provider retries | Same event id → `duplicate` 200. Different event id for an already-paid order → `duplicate` 200 without reprocessing. |

Delivery semantics: outbox consumers are **at-least-once**; tracking broadcasts are idempotent because every status event is a full state snapshot computed from the database.

---

## 11. Design trade-offs

| Decision | Alternative | Why this choice |
|---|---|---|
| PostgreSQL job table + `SKIP LOCKED` | Redis/Kafka/SQS | One transactional store for state + queue: job enqueue commits atomically with the READY transition. Zero extra infrastructure, adequate for 300 orders / 2 min and 50k orders/day (≈ 0.6 orders/s average). |
| Reservation row holds capacity from offer until delivery | decrement a counter column | A counter needs extra locking and can drift; rows + partial index + trigger make capacity countable and auditable, and declined/expired offers release cleanly. |
| SSE instead of WebSocket | WebSocket | Unidirectional server→client fits tracking, works over plain HTTP, auto-reconnect with `Last-Event-ID`, no extra upgrade handling. |
| In-process SSE fan-out | Redis pub/sub / STOMP relay | Single deployable is the brief; hub is one map keyed by order id. Scaling to multiple instances would move the hub behind pub/sub — noted below. |
| Rule-based delay classification | LLM classification | Reproducible, testable, explainable labels for ops; the LLM only narrates. |
| Straight-line ETA | road routing API | Free-tier constraint. The method string and note are always returned so no one mistakes it for routing. |
| Optimistic `@Version` | pessimistic row locks | Locking is confined to short critical sections (single-row updates, no external calls inside transactions), so pessimistic locks are simpler to reason about for correctness. |
| Shared DB across integration tests with city-offset isolation | DB reset per test | Fast suite (one JVM, one container pair); each test class uses a different city coordinate so rider GEO sets never interfere. |

### Known scaling limits (honest)
* SSE hub and `ThreadPoolTaskExecutor` are per-instance. Horizontal scaling needs a shared pub/sub for tracking events (Redis pub/sub, Postgres `LISTEN/NOTIFY`) and a sticky/stateless SSE design (any instance can serve any order if events are broadcast).
* The dispatch worker polls every 100 ms; latency floor is the poll interval + offer acceptance time by the client.
* No authentication refresh tokens or token revocation — access tokens live 24 h.
* Single-city, single-currency assumptions (INR), delivery fee is global config.
