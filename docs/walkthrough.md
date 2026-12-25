# 20-minute walkthrough script

A time-boxed narrative for the Tomato Live backend. Keep ARCHITECTURE.md open for the diagrams
(§5 dispatch sequence, §9 concurrency table) and the repo open in your editor.

---

## 0:00 – 2:00  Problem and shape of the system

* One city, 50,000 orders/day ≈ 0.6 orders/s average, peaks of ~10/s. The hard part is not throughput;
  it is **correctness under races** (one order → one rider, rider never over capacity) plus **live visibility**.
* One Spring Boot 3.3.5 / Java 21 modular monolith. Modules own their tables; cross-module access goes
  through two ports (`OrderQueryPort`, `DispatchPort`). Two stores with split responsibilities:
  **Postgres = money + invariants + durable queue**, **Redis GEO = ephemeral live presence**.
* Deployed: Render (Singapore, Docker) + Neon Postgres + Upstash Redis. URL: https://tomato-live-6udm.onrender.com
  (docs at `/docs`).

## 2:00 – 5:00  Auth, API contract, idempotency

* `auth/` — BCrypt(10), HS256 JWT (24 h), roles CUSTOMER/RESTAURANT/RIDER/ADMIN, ownership checks in every
  service (not only at the controller), Bean Validation, one error envelope with `correlation_id`
  (`GlobalExceptionHandler` + `SecurityConfig` entry point/denied handler write the same shape).
* `POST /api/orders` with `Idempotency-Key`: request is hashed (SHA-256 of canonical JSON), the key row is
  inserted **in the same transaction as the order** behind `UNIQUE (user_id, idem_key)`.
  Same key + same hash → 200 with the original order. Same key + different hash → 409 `IDEMPOTENCY_KEY_REUSED`.
  Two concurrent duplicates: loser hits the unique index, re-reads the winner's row and returns it.
* State machine: `OrderStatus.allowedNext()` is the single source of truth. `ACCEPTED` requires
  `payment_status = PAID`; `READY` requires an earlier acceptance and writes the dispatch job in the same tx.

## 5:00 – 11:00  Dispatch — the core (this is where the points are)

Walk the sequence diagram (ARCHITECTURE.md §5):

1. **READY → job, atomically.** `DispatchService.enqueueForReadyOrder` inserts `dispatch_jobs … ON CONFLICT DO NOTHING`
   in the READY transaction. HTTP returns immediately; nothing matches riders in the request thread.
   After the commit an `afterCommit` hook publishes `DispatchWakeupEvent`; the worker schedules an immediate
   poll on its executor (never the HTTP thread), so the offer exists ~30 ms (P50) after READY instead of
   waiting for the 100 ms poll tick — the scheduled poll stays as the safety net.
2. **Queue = Postgres + `FOR UPDATE SKIP LOCKED`.** `DispatchWorker` polls every 100 ms, claims a batch with
   `status='RUNNING', locked_until = now()+15s, attempts+1`, and runs them on a bounded pool. A dead
   worker's lease expires and the next poll steals the job. `attempts ≥ 30` → `FAILED` + `DISPATCH_FAILED` event.
3. **Candidate scan.** `GEOSEARCH key FROMLONLAT lng lat BYRADIUS 5km ASC WITHDIST WITHCOORD COUNT 50`,
   drop riders whose heartbeat ZSET score is older than 60 s, skip riders already offered this order.
4. **Reserve + offer atomically** (`OfferService.tryCreateOffer`):
   `SELECT rider FOR UPDATE` → count `ACTIVE` reservations < capacity → insert reservation (trigger
   `trg_rider_capacity` re-checks under its own lock) → insert offer `PENDING expires_at = now+30s`
   (unique partial index = one PENDING offer per order) → job `WAITING_OFFER(run_after = expires_at)` →
   outbox `OFFER_CREATED`. Any violation (unique index or trigger) rolls back and the loop tries the next rider.
5. **Accept** (`OfferService.doAccept`): `SELECT offer FOR UPDATE` → status PENDING → **compare `expires_at`
   with the DB clock** → `ACCEPTED` → insert `assignments` (unique ACTIVE per order) → `OrderAssignmentService.assignRider`
   locks the order, verifies READY and `rider_id IS NULL` → job `COMPLETED` → outbox.
6. **Expire / decline**: offer → EXPIRED/DECLINED, reservation → RELEASED, job → `QUEUED(run_after=now)`,
   the worker excludes that rider and offers the next nearest.

**The three questions they will ask**

* *How do you prevent double assignment?* Four layers, top one is the only one that must be right:
  one PENDING offer per order (partial unique index); accept serialised by the offer row lock; one ACTIVE
  assignment per order (partial unique index) + `rider_id` check under the order row lock; capacity trigger.
* *Rider accepts after the timeout?* The lock is taken first, expiry is checked against the database clock.
  If the sweeper hasn't run yet, the accept path expires the offer itself (commits EXPIRED + RELEASED + re-queued)
  and returns 409 `OFFER_EXPIRED`. Late accepts are impossible even if the scheduler is dead.
* *How do location writes scale?* Two Redis commands per ping (O(log N)); the Postgres snapshot is throttled
  to once per 30 s per rider via `SET NX EX 30`; offline detection is one ZRANGEBYSCORE sweep every 5 s and
  evicts stale riders from GEO so searches never see them.

**Evidence:** `DispatchConcurrencyIntegrationTest` (8 concurrent accepts; capacity-1 rider; expiry; decline;
raw-SQL constraint attacks) and the load simulation — 100 riders, 300 orders, 120 s:
**300/300 assigned, P50 293 ms, P95 584 ms, P99 721 ms, 0 double assignments, 0 duplicate reservations,
0 capacity violations, 0 failed jobs** (`docs/load-simulation-results.json`).

*Double-load headroom:* the same simulation at **2× (200 riders, 600 orders, 120 s)**:
**600/600 assigned, assignment P50 326 ms, P95 921 ms, P99 1652 ms; engine decision latency P50 33 ms,
P95 309 ms, P99 874 ms; 0 double assignments, 0 duplicate reservations, 0 capacity violations, 0 failed jobs** (`docs/load-simulation-results-2x.json`). The first 2× run saturated the
10-connection pool; the fix was pool 25 + Tomcat 300 threads + collapsing the two hottest queries (offers poll
and location ping) to one statement each — worth mentioning as evidence of load-driven tuning rather than guessing.

## 11:00 – 14:00  Live tracking and ETA

* `GET /api/orders/{id}/track` → SSE. Ownership check → emitter registered in a per-order channel → **snapshot**
  sent immediately (status, rider, ETA, method, timestamps). Then `location` + `eta` on every rider ping
  (throttled 1/s per order, `TrackerService.broadcastLocation`), `status` on every outbox event for the order.
  Event ids are monotonic per order; heartbeats every 15 s; emitters removed on completion/timeout/error;
  terminal status sends the final event and closes the stream.
* ETA: haversine rider→dropoff ÷ 6.5 m/s (+ pickup buffer while READY). Before a rider exists it is
  restaurant→dropoff + buffer. Every payload carries `eta_method = straight_line_distance/assumed_speed` and a
  note that this is not road routing. `EtaCalculatorTest` covers distance/floor/linearity.
* Production gotcha we fixed: SSE completion re-dispatches as `DispatcherType.ASYNC`; Spring Security must not
  re-authorise that dispatch (`dispatcherTypeMatchers(ASYNC, ERROR).permitAll()`), otherwise Tomcat logs
  "Unable to handle the Spring Security Exception because the response is already committed".

## 14:00 – 16:00  Payments

* `WebhookSignatureVerifier`: parse `t` and one or more `v1`; reject |now − t| > 300 s; HMAC-SHA256 over
  `"<t>.<raw body>"`; `MessageDigest.isEqual` comparing every candidate (no early exit).
* `PaymentService`: verify → insert `payment_events(id = provider event id)` as the dedup key → `markPaid`
  locks the order, checks amount == total, sets `PAID`, writes `payments` row + outbox event.
  Replays → `duplicate` 200; amount mismatch → `ignored` + no state change; forged/tampered/stale → 401.
* `ACCEPTED` is gated on `PAID` (`409 PAYMENT_REQUIRED`).

## 16:00 – 18:00  AI support

* `POST /api/support/ask` → authorise → `DelayClassifier` (deterministic, rule-based, 5 labels) → if
  `GEMINI_API_KEY` is set: `generateContent` with `functionDeclarations` for `getOrderDetails`,
  `getRiderLocation`, `calculateETA`, `getDelayReason`; loop max 4 rounds; 12 s timeout. Tool errors go back to
  the model as `{error: …}` so it says "unavailable" instead of inventing. No key / any failure → the
  deterministic answer assembled from the same four tools (`source: "fallback"`). The response always carries
  `tools_used`, so grounding is auditable.
* Hardening worth naming: tool calls are **bound to the authorised order** (a model-supplied `order_id` pointing elsewhere is ignored, never queried); 12 s per-call timeouts plus a **20 s total budget** across tool rounds; **one retry on 429/5xx**; model turns are echoed back verbatim so Gemini 3 `thoughtSignature` survives multi-turn function calling; the deterministic fallback is question-aware ("why is it late?" leads with the delay reason, "where is my order?" leads with status + rider + ETA).
* `GeminiClientTest` drives the real loop against a stub Gemini HTTP server and asserts the exact request contract; live answers on the deployment come back `source: "gemini"` with `tools_used` listed in the response.
* Important honesty point: the classifier is not an LLM; it is testable rules so ops gets stable labels.

## 18:00 – 20:00  Results, limits, what I would do next

* `mvn test` → 68/68 on Testcontainers Postgres 16 + Redis 7; `-Pload-tests` → the numbers above; prod smoke
  script `scripts/prod-smoke.mjs` against the live Render URL.
* Honest limits: ETA is straight-line; SSE hub is in-process (multi-instance needs shared pub/sub);
  free-tier cold starts; all three bonus items are implemented — rate limiting (429 + Retry-After + X-RateLimit headers), route batching (shared `batch_id`, `GET /api/riders/{id}/route`), surge-aware assignment (`DispatchScorer`, `surge_multiplier` on offers).
* Next with more time: Redis pub/sub or LISTEN/NOTIFY for cross-instance SSE, stale-offer re-offer after
  full circle, per-rider route batching (a second order on the same route), surge-aware scoring and rate limiting at the gateway.

---

## Demo commands (run live if asked)

```bash
# full journey against production (creates 1 actor set + 1 order, ends DELIVERED)
node scripts/prod-smoke.mjs https://tomato-live-6udm.onrender.com

# local: whole suite and the 2-minute simulation
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn test
mvn test -Pload-tests

# inspect a live order
curl -s https://tomato-live-6udm.onrender.com/docs -o /dev/null -w "%{http_code}\n"
```

## Quick answers to likely follow-ups

| Question | Answer |
|---|---|
| Why a Postgres queue and not Kafka/SQS? | Job row commits in the same transaction as the READY transition — no dual-write problem, no extra infra; 300 orders/2 min and 50k/day are far below its ceiling. |
| Why reservations instead of a counter? | Countable, auditable rows with partial indexes + trigger; release on decline/expiry is a single status flip; counter drift is impossible. |
| What if two workers pick the same rider for different orders? | `SELECT rider FOR UPDATE` serialises them; the second counts `ACTIVE` reservations after the first commits and either fits (capacity ≥ 2) or skips to the next candidate. |
| What if the offer expires exactly as the rider accepts? | The accept holds the offer row lock; the check `expires_at > now()` decides one winner. Expiry sweeper skips rows that are no longer PENDING. |
| Does tracking re-send state on reconnect? | Yes — every connection gets a full snapshot; `Last-Event-ID` is accepted but state is always re-sent in full. |
| Where are secrets? | Only in environment variables on Render; repo contains `.env.example` with placeholders. `.neon` is git-ignored. |
