# Tomato Live

Backend for a city-scale food delivery dispatch system: orders, signed payments, an asynchronous
queue-driven dispatch engine that assigns the nearest free rider without ever double-assigning or
overloading a rider, live SSE tracking with an updating ETA, and an AI support assistant that
answers only from real order data.

Built for the **India AI Open — Backend Engineering Challenge (Round 2)**.

* **Deployed API:** https://tomato-live-6udm.onrender.com (Render free tier — first call after idle may take 30–60 s to wake)
* **Swagger / OpenAPI:** `{BASE_URL}/docs` (also `/v3/api-docs`)
* **Health:** `{BASE_URL}/health` and `{BASE_URL}/actuator/health`

---

## 1. Overview

One city, 50,000 orders/day. When food is ready the nearest available rider must be offered the
order within seconds; one order never goes to two riders, a rider never carries more than their
capacity, customers watch the rider move live with an ETA, payments arrive as signed webhooks, and
support questions are answered from tool calls over the real order store.

Architecture is a **modular monolith**: a single Spring Boot 3 (Java 21) application with clear module
boundaries, PostgreSQL as the source of truth and durable job queue, and Redis GEO for live rider
presence. See [ARCHITECTURE.md](ARCHITECTURE.md) for diagrams and the full design.

---

## 2. Features

| Area | What is implemented |
|---|---|
| **Auth (M1)** | Registration + login, BCrypt (cost 10), JWT access tokens, 4 roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), resource ownership checks, Bean Validation on every request, one error envelope with correlation id. |
| **Orders (M2)** | `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` state machine, cancellation rules by role/state, idempotent creation via `Idempotency-Key` (stores key + SHA-256 request hash; replay returns original order, different payload is `409`), totals computed server-side, payment gate before `ACCEPTED`. |
| **Rider locations (M3)** | `POST /api/riders/{id}/location` → Redis `GEOADD` + heartbeat `ZADD`; nearest-rider via `GEOSEARCH BYRADIUS ASC WITHDIST`; riders silent > 60 s marked `OFFLINE` (and removed from the live GEO set); throttled Postgres snapshot of last position. |
| **Dispatch (M4)** | READY inserts a `dispatch_jobs` row in the same transaction; `FOR UPDATE SKIP LOCKED` workers claim jobs; nearest-first candidate scan; atomic capacity reservation (`SELECT … FOR UPDATE` + trigger); 30 s offers; accept, decline, expiry; reservation released and next rider tried; lease-based crash recovery. Zero double assignments under load (proven by tests). |
| **Tracking (M5)** | `GET /api/orders/{id}/track` SSE: immediate snapshot, `status`, `location`, `eta` events with event ids, heartbeats, ownership check, cleanup on disconnect/terminal state, ETA recomputed on every ping from real rider positions. |
| **Payments (M6)** | `POST /api/payments/webhook`: HMAC-SHA256 over `t.rawBody`, constant-time compare, timestamp tolerance 300 s, replay-safe via `payment_events` PK, amount and order validation, idempotent settlement. |
| **AI support (M7)** | `POST /api/support/ask` with Gemini function calling (`gemini-3.5-flash-lite`) over four backend tools (`getOrderDetails`, `getRiderLocation`, `calculateETA`, `getDelayReason`). The model must call tools before answering; its tool calls are **bound to the order the caller is authorised for** (a different `order_id` argument is ignored, never queried). 12 s per-call timeouts + 20 s total budget, one retry on 429/5xx, model turns echoed verbatim (keeps `thoughtSignature`), deterministic rule-based delay classification (`RESTAURANT_DELAY`, `RIDER_UNAVAILABLE`, `TRAFFIC_DELAY`, `PAYMENT_DELAY`, `UNKNOWN`), and a question-aware deterministic fallback assembled from the same tools when the key is missing or Gemini fails. Live-verified on the deployment: `source: "gemini"` answers to "Where is my order?", "Why is it late?", "What items did I order…". |
| **Eval hooks** | `POST /api/eval/actors` (creates real users/profiles + live rider pings, returns ids + JWTs), `GET /api/riders/{id}/offers` — exact response shapes, gated by `EVAL_MODE=true`. |
| **Engineering** | Flyway migrations, constraint-backed invariants, Testcontainers integration tests, transaction outbox, structured logs with correlation ids, OpenAPI docs, Dockerfile, Render/Neon/Upstash config. |

**Good-to-have:** G1 integration tests for dispatch races ✅ · G2 simulator script ✅ (`scripts/simulate.mjs` and the tagged load test).

**Bonus (all three):** ✅ **rate limiting** (per-user / per-IP token buckets, 429 + `Retry-After` + `X-RateLimit-*` headers) · ✅ **route batching** (a second order batched onto one rider's route, shared `batch_id`, `GET /api/riders/{id}/route`) · ✅ **surge-aware assignment** (zone demand ÷ supply widens the search radius and prefers local riders; factor recorded on each offer).

---

## 3. Technology stack

| Layer | Choice |
|---|---|
| Language / runtime | Java 21 |
| Framework | Spring Boot 3.3.5 (Web, Security, Data JPA, Data Redis, Validation, Actuator) |
| Build | Maven 3.9 |
| Database | PostgreSQL 14+ (tested on 16), Flyway migrations, Hibernate `ddl-auto: validate` |
| Cache / geo | Redis 7 (`GEO` + sorted sets) via Lettuce |
| Queue | PostgreSQL table + `FOR UPDATE SKIP LOCKED` |
| Realtime | Spring MVC `SseEmitter` |
| Auth | `jjwt` 0.12.6 (HS256) |
| Docs | springdoc-openapi 2.6.0 (`/docs`) |
| AI | Gemini REST API (`generateContent` + `functionDeclarations`) |
| Tests | JUnit 5, AssertJ, Testcontainers 1.21.3 (Postgres + Redis) |
| Deploy | Docker, Render (app), Neon (Postgres), Upstash (Redis) |

---

## 4. Prerequisites

* JDK 21 (`java -version` → 21.x)
* Maven 3.9+
* Docker (for tests and for running Postgres/Redis locally)
* Node 18+ only if you want to run `scripts/simulate.mjs`

---

## 5. Installation

```bash
git clone <your-repo-url> tomato-live
cd tomato-live
cp .env.example .env        # edit values as needed
```

---

## 6. Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `PORT` | `8080` | HTTP port (Render injects its own) |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/tomato` | JDBC URL (Neon needs `?sslmode=require`) |
| `DB_USER` / `DB_PASSWORD` | `tomato` / `tomato` | Database credentials |
| `DB_POOL_SIZE` | `25` | Hikari max pool (use 10 on free tiers) |
| `TOMCAT_MAX_THREADS` | `300` | Tomcat request threads (headroom for 2× concurrent clients) |
| `REDIS_URL` | `redis://localhost:6379` | Use `rediss://…` for Upstash TLS |
| `JWT_SECRET` | dev value | HS256 key, ≥ 32 bytes |
| `JWT_TTL` | `PT24H` | Access token lifetime |
| `ADMIN_EMAIL` / `ADMIN_PASSWORD` | `admin@tomato.live` / `Admin@12345` | Admin account seeded on first boot |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Webhook HMAC secret — **keep the challenge value on the evaluated deployment** |
| `PAYMENT_TOLERANCE_SECONDS` | `300` | Allowed clock skew for `t=` |
| `EVAL_MODE` | `false` | Must be `true` to expose `POST /api/eval/actors` |
| `GEMINI_API_KEY` | empty | Enables real Gemini answers; empty → grounded fallback |
| `GEMINI_MODEL` | `gemini-3.5-flash-lite` | Model name |
| `GEMINI_TIMEOUT_MS` | `12000` | Connect/read timeout |
| `DISPATCH_OFFER_TTL_SECONDS` | `30` | Offer validity |
| `DISPATCH_RADIUS_KM` | `5` | Candidate search radius |
| `CORS_ALLOWED_ORIGINS` | `*` | Comma-separated origins or `*` |
| `DELIVERY_FEE` | `30.00` | Flat delivery fee added to subtotal |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -Xss512k` | JVM flags for containers |

Full list in [.env.example](.env.example). Secrets are only ever read from the environment; nothing is committed.

---

## 7. Database setup

**Local (Docker):**

```bash
docker run -d --name tomato-pg -e POSTGRES_DB=tomato -e POSTGRES_USER=tomato -e POSTGRES_PASSWORD=tomato -p 5432:5432 postgres:16-alpine
```

**Neon (free tier):** create a project, copy the connection string and convert it to JDBC form:

```
DATABASE_URL=jdbc:postgresql://<user>:<password>@<host>/tomato?sslmode=require
DB_USER=<user>
DB_PASSWORD=<password>
```

Schema is created/upgraded automatically by Flyway on startup (`src/main/resources/db/migration/V1__init.sql`).

---

## 8. Redis setup

**Local (Docker):**

```bash
docker run -d --name tomato-redis -p 6379:6379 redis:7-alpine
```

**Upstash (free tier):** create a Redis database and copy the TLS URL:

```
REDIS_URL=rediss://default:<password>@<host>:6379
```

---

## 9. Run instructions

**A. Local with Docker for Postgres/Redis:**

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)   # macOS; any JDK 21 works
mvn spring-boot:run
```

**B. Everything in Docker Compose:**

```bash
docker compose up --build
# API on http://localhost:8080, docs at http://localhost:8080/docs
```

**C. Build and run the image manually:**

```bash
docker build -t tomato-live .
docker run --rm -p 8080:8080 \
  -e DATABASE_URL='jdbc:postgresql://host:5432/tomato' -e DB_USER=tomato -e DB_PASSWORD=tomato \
  -e REDIS_URL='redis://host:6379' -e EVAL_MODE=true -e PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
  tomato-live
```

**D. Quick smoke test:**

```bash
curl -s http://localhost:8080/health
curl -s http://localhost:8080/actuator/health
open http://localhost:8080/docs
```

Graceful shutdown is enabled (`server.shutdown=graceful`, 20 s drain) and the dispatch pool waits for in-flight jobs. `PORT` is honoured for Render.

---

## 10. API documentation

Interactive OpenAPI UI: **`/docs`** — raw spec at `/v3/api-docs`.

| Method & path | Auth | Purpose |
|---|---|---|
| `POST /api/auth/register` | – | Register customer / restaurant / rider |
| `POST /api/auth/login` | – | Get JWT (`access_token`, `expires_in`, `user.profile_id`) |
| `GET /api/auth/me` | any | Current user + profile id |
| `POST /api/orders` | customer | Create order. `Idempotency-Key` header optional but honoured on retries |
| `GET /api/orders/{id}` | owner / assigned rider / admin | Order JSON incl. `id`, `status`, `total`, `payment_status`, `rider_id` |
| `GET /api/orders` | any | Role-scoped list (optional `?status=`) |
| `POST /api/orders/{id}/status` | role-dependent | `{"status": "ACCEPTED" \| "READY" \| "PICKED_UP" \| "DELIVERED" \| "CANCELLED"}` |
| `GET /api/orders/{id}/track` | owning customer / admin | SSE stream: `snapshot`, `status`, `location`, `eta` |
| `POST /api/riders/{id}/location` | that rider | `{"lat":13.0827,"lng":80.2707}` — ping every ~5 s |
| `GET /api/riders/{id}/location` | any authenticated | Latest known position |
| `GET /api/riders/{id}` | any authenticated | Rider profile (capacity, online, last_seen_at) |
| `POST /api/riders/{id}/availability` | that rider | `{"online": false}` takes the rider offline |
| `GET /api/riders/{id}/offers` | that rider | `{"offers":[{"offer_id":"…","order_id":"…"}]}` |
| `POST /api/riders/{id}/offers/{offerId}/accept` | that rider | Accept within TTL; `409 OFFER_EXPIRED` if late |
| `POST /api/riders/{id}/offers/{offerId}/decline` | that rider | Decline; next rider is tried immediately |
| `GET /api/restaurants/{id}` · `/menu` | any authenticated | Profile and menu |
| `POST /api/restaurants/{id}/menu-items` | owner | Add a menu item |
| `GET /api/restaurants/{id}/orders` | owner | Incoming orders (optional `?status=`) |
| `POST /api/payments/webhook` | HMAC signature | Payment provider callback |
| `POST /api/support/ask` | order participant / admin | `{"order_id":"…","question":"Where is my order?"}` |
| `POST /api/eval/actors` | `EVAL_MODE=true` | Create riders/restaurants/customers, return ids + JWTs |
| `GET /health`, `/actuator/health` | – | Liveness |

JSON uses `snake_case` everywhere, matching the evaluator's contract.

### Error envelope

```json
{
  "timestamp": "2026-12-23T14:00:04.850Z",
  "status": 409,
  "code": "OFFER_EXPIRED",
  "message": "This offer has expired and can no longer be accepted",
  "path": "/api/riders/…/offers/…/accept",
  "correlation_id": "b278ff0f"
}
```

Codes you will see: `VALIDATION_ERROR`, `MALFORMED_REQUEST`, `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `INVALID_TRANSITION`, `PAYMENT_REQUIRED`, `IDEMPOTENCY_KEY_REUSED`, `OFFER_EXPIRED`, `OFFER_NOT_ACTIVE`, `CONFLICT`, `INVALID_SIGNATURE`, `SIGNATURE_EXPIRED`, `INTERNAL_ERROR`.

### End-to-end example (curl)

```bash
BASE=http://localhost:8080

# 1. seed actors (EVAL_MODE=true)
ACTORS=$(curl -s -X POST $BASE/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":13.0827,"lng":80.2707},"rider_capacity":2}')
RIDER_ID=$(echo $ACTORS | jq -r '.riders[0].id');     RIDER_TOKEN=$(echo $ACTORS | jq -r '.riders[0].token')
REST_ID=$(echo $ACTORS | jq -r '.restaurants[0].id');  REST_TOKEN=$(echo $ACTORS | jq -r '.restaurants[0].token')
CUST_TOKEN=$(echo $ACTORS | jq -r '.customers[0].token')

# 2. rider starts pinging
curl -s -X POST $BASE/api/riders/$RIDER_ID/location -H "Authorization: Bearer $RIDER_TOKEN" \
  -H 'Content-Type: application/json' -d '{"lat":13.0827,"lng":80.2707}'

# 3. customer orders (idempotent)
ORDER=$(curl -s -X POST $BASE/api/orders -H "Authorization: Bearer $CUST_TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d "{\"restaurant_id\":\"$REST_ID\",\"delivery_lat\":13.09,\"delivery_lng\":80.27,\"items\":[{\"name\":\"Tomato Dosa\",\"quantity\":2,\"unit_price\":210}]}")
ORDER_ID=$(echo $ORDER | jq -r '.id'); TOTAL=$(echo $ORDER | jq -r '.total')

# 4. signed payment webhook
BODY="{\"id\":\"evt-1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"$ORDER_ID\",\"amount\":$TOTAL}}"
TS=$(date +%s); SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac 'whsec_aiopen_r2_test' -hex | sed 's/^.* //')
curl -s -X POST $BASE/api/payments/webhook -H 'Content-Type: application/json' \
  -H "X-Signature: t=$TS,v1=$SIG" -d "$BODY"

# 5. restaurant accepts and marks READY → dispatch happens asynchronously
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $REST_TOKEN" -H 'Content-Type: application/json' -d '{"status":"ACCEPTED"}'
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $REST_TOKEN" -H 'Content-Type: application/json' -d '{"status":"READY"}'

# 6. rider sees the offer and accepts; customer can watch SSE
curl -s $BASE/api/riders/$RIDER_ID/offers -H "Authorization: Bearer $RIDER_TOKEN"
curl -s -N $BASE/api/orders/$ORDER_ID/track -H "Authorization: Bearer $CUST_TOKEN" -H 'Accept: text/event-stream'
```

---

## 11. Test instructions

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)

mvn test                 # 68 unit + integration tests (Testcontainers: Postgres + Redis)
mvn test -Pload-tests                        # 1×: 100 riders / 300 orders / 2 minutes (~3 min)
mvn test -Pload-tests -Dload.scale=2         # 2×: 200 riders / 600 orders / 2 minutes
# any dimension overridable: -Dload.riders=… -Dload.orders=… -Dload.duration-seconds=… -Dload.capacity=…
```

**Production smoke test** (against the live deployment — creates one disposable actor set + one order, ends `DELIVERED`):

```bash
node scripts/prod-smoke.mjs https://tomato-live-6udm.onrender.com
```

**Test layout**

| Test | Kind | Covers |
|---|---|---|
| `OrderStatusTest` | unit | full transition matrix, legality, terminal states |
| `WebhookSignatureVerifierTest` | unit | valid, tampered, wrong secret, stale timestamp, malformed header, multi-v1 |
| `EtaCalculatorTest` | unit | haversine distance, ETA formula, floor, linearity |
| `DelayClassifierTest` | unit | every delay reason and its boundaries |
| `DispatchScorerTest` | unit | surge factor math (demand ÷ supply, clamp), radius widening (≤ 2×), batching preference, surge-zone preference, composed score |
| `BatchingAndSurgeIntegrationTest` | integration | second order batched onto the same rider (shared `batch_id`, `batch_with_order_id`), 4-stop route with pickup before drop-off, capacity still enforced for batches, route ownership 403, surge factor > 1 recorded when demand exceeds supply |
| `TokenBucketTest` | unit | capacity, continuous refill, cap, `Retry-After` rounding, idle tracking |
| `RateLimitServiceTest` | unit | per-key isolation, limit/remaining reporting, zero-limit disable, limit change resets bucket |
| `RateLimitIntegrationTest` | integration | 30 logins from one `X-Forwarded-For` IP → 31st is `429 RATE_LIMITED` with `Retry-After`; another IP unaffected; authenticated responses carry `X-RateLimit-*` |
| `GeminiClientTest` | unit | tool-calling loop against a stub Gemini HTTP server: exact request contract (tool declarations, verbatim model turn with `thoughtSignature`, `functionResponse` with the tool result), tool failure returned to the model as `{error}`, one retry on 503, 404 not retried, missing parts, total time budget, unconfigured key |
| `OrderLifecycleIntegrationTest` | integration | register/login, idempotent create + key reuse, payment gate, role/ownership checks, full PLACED→DELIVERED through the queue, cancellation rules, validation envelope, admin access |
| `PaymentWebhookIntegrationTest` | integration | forged/tampered/stale signatures, exact replay, second event id, amount mismatch, unknown order, unknown type, malformed body |
| `DispatchConcurrencyIntegrationTest` | integration | capacity 1 never gets two orders, 8 concurrent accepts → one assignment, pickup/delivery frees capacity, **late accept after expiry → 409 + reservation released + job re-queued**, decline moves to next nearest, raw SQL attempts to violate each DB constraint are rejected |
| `TrackingSseIntegrationTest` | integration | real SSE client: snapshot on connect, status push, location + ETA push on ping, pick-up push, DELIVERED + stream close, 403/401 |
| `SupportAndEvalIntegrationTest` | integration | eval actors are real users with working JWTs, support answers contain real status and tools used, delay reason persisted, access control |
| `LoadSimulationTest` (`@Tag("load")`) | load | 100 riders, 300 orders over 2 minutes, riders pinging every 5 s |

### Load simulation results

Real output of `mvn test -Pload-tests` (written by the test to [`docs/load-simulation-results.json`](docs/load-simulation-results.json)):

| Metric | Result |
|---|---|
| Scenario | 100 riders (capacity 2), 10 restaurants, 50 customers, 300 orders paced over 120 s, riders pinging every 5 s from drifting positions |
| Orders created / reached READY | 300 / 300 |
| Orders assigned | **300** (0 unassigned, drain took 680 ms) |
| **Dispatch decision latency (READY → first offer row)** | **P50 35.4 ms · P95 77.3 ms · P99 205 ms** · mean 42.7 ms (300 samples) |
| Dispatch latency (READY → rider accepted) | **P50 270.2 ms · P95 593.5 ms · P99 674.1 ms** · mean 284.5 ms (300 samples) |
| Riders' activity | 2,338 location pings · 300 offers seen · 300 accepted · 0 late accepts |
| Dispatch jobs failed | 0 |
| Double assignments · duplicate active reservations · capacity violations | **0 · 0 · 0** |

Full JSON: [`docs/load-simulation-results.json`](docs/load-simulation-results.json) (written by the test itself, not hand-edited).

*What the numbers mean:* two latencies are reported. **Decision latency** is `first offer.created_at − order.ready_at` — the engine's own speed from the READY commit to a rider being offered the order. **Assignment latency** is `assignments.assigned_at − order.ready_at` and additionally includes the simulated rider client's offer-poll interval (250–650 ms), so it is always the larger number. On a laptop shared with a busy desktop the tail percentiles move a lot between runs (P50 is stable; earlier runs measured assignment P50 293–332 ms and decision P50 ~28–33 ms). Every run ended 300/300 with all invariants at zero.

### 2× load (double the brief's requirement)

The same simulation scaled to **200 riders · 600 orders · 20 restaurants · 100 customers over 120 s**, riders pinging every 5 s (~480 HTTP req/s at the client):

```bash
mvn test -Pload-tests -Dload.scale=2      # writes docs/load-simulation-results-2x.json
```

| Metric | 1× (brief) | 2× |
|---|---|---|
| Riders / orders / window | 100 / 300 / 120 s | **200 / 600 / 120 s** |
| Orders assigned | 300 / 300 | **600 / 600** (0 unassigned, drain 1.17 s) |
| **Decision latency (READY → first offer)** P50 / P95 / P99 | 33 / 359 / 1300 ms | **379 / 1220 / 2922 ms** (mean 527 ms) † |
| Assignment latency (READY → rider accepted) P50 / P95 / P99 | 319 / 968 / 1944 ms | **795 / 1998 / 3879 ms** (mean 974 ms) † |
| Location pings | 2,397 | **7,057** |
| Offers accepted | 300 | **600** |
| Double assignments · duplicate reservations · capacity violations · failed jobs | 0 · 0 · 0 · 0 | **0 · 0 · 0 · 0** |

Full JSON: [`docs/load-simulation-results-2x.json`](docs/load-simulation-results-2x.json) (latest run, all bonus features enabled). **† Host noise:** the app and the simulated clients share this laptop, whose load average was 43 during the latest run (a desktop app pinned at ~110% CPU); the identical test measured decision **28–33 ms P50** and assignment **278–326 ms P50** on quieter runs of the same code. Invariants (600/600 assigned, zero double assignments / duplicate reservations / capacity violations) held in every run.

**Bonus metrics in the simulation:** `batched_assignments: 0`, `surge_aware_offers: 0` — by design of this scenario: riders accept and deliver within a few hundred ms (no overlapping active assignment to batch onto) and supply (200 riders) always exceeds demand (~5 orders/s), so surge stays at 1.00. Batching and surge are exercised deterministically in `BatchingAndSurgeIntegrationTest` and `DispatchScorerTest` instead.

**What the first 2× attempt exposed (and what was changed):** at 200 riders the Hikari pool (10 connections) saturated within ~25 s (`total=10, active=10, waiting=158`) and requests cascaded into 5 s connection timeouts. Fixes, all verified by the run above:

| Change | Before | After |
|---|---|---|
| Hikari max pool (`DB_POOL_SIZE`) | 10 | **25** default (10 on Render free tier) |
| Hikari connection timeout | 5 s | 10 s |
| Tomcat threads (`TOMCAT_MAX_THREADS`) / accept queue / max connections | 200 / 100 / 8192 | **300 / 200 / 8192** |
| `GET /api/riders/{id}/offers` (polled by every rider ~2×/s) | 2 transactions (ownership SELECT + offers SELECT) | **1 SQL statement** (LEFT JOIN ownership + open offers) |
| `POST /api/riders/{id}/location` | ownership SELECT + online UPDATE | **1 ownership-checked UPDATE** |
| Durable location snapshot | SELECT + INSERT/UPDATE | **single `INSERT … ON CONFLICT DO UPDATE`** |

### Latency work (making it fast, measured)

| Change | Effect |
|---|---|
| **Event-driven dispatch wake-up** — READY commit, offer decline and offer expiry publish `DispatchWakeupEvent` via `afterCommit`; `DispatchWorker` schedules an immediate poll on its executor (never the HTTP thread). The 100 ms scheduled poll stays as the safety net. | An offer is created within **~28–33 ms (P50)** of the READY commit instead of waiting for the next poll tick. |
| **Ping path in one Redis pipeline** — `GEOADD` + heartbeat `ZADD` + snapshot-slot `SET NX EX` in one `executePipelined` round trip (was 3 round trips; the app and Upstash are in different regions). | 2 fewer network round trips on every 5-second ping. |
| **Hot-path indexes (Flyway `V2__hot_path_indexes.sql`)** — full indexes on `rider_offers(order_id)`, `rider_reservations(order_id, created_at)`, `assignments(order_id)`, `payment_events(order_id)`. | Order history lookups stay index scans as tables grow. |
| **Load test reports both latencies** (`dispatch_decision_latency_ms` + `dispatch_latency_ms`). | The engine's own speed is separated from the client's poll interval. |

All 68 unit/integration tests pass after these changes.

### Bonus: rate limiting (working live)

`com.tomato.ratelimit` puts a token bucket in front of every `/api/**` route, keyed by authenticated user id (or client IP for anonymous endpoints: login, webhook, eval hook). The filter runs after JWT authentication, is a no-op for `/api/orders/{id}/track` (long-lived SSE), and returns the standard error envelope with HTTP 429 plus `Retry-After` and `X-RateLimit-Limit` / `X-RateLimit-Remaining` headers. Counters are in-memory per instance (single container; no network hop on the hot path) and idle buckets are evicted every 5 minutes.

| Route class | Default limit (per minute) |
|---|---|
| `POST /api/orders` | 120 per user |
| `POST /api/riders/{id}/location` | 120 per rider |
| `GET /api/riders/{id}/offers` | 600 per rider |
| `POST /api/support/ask` | 20 per user |
| `POST /api/auth/login` | 30 per IP |
| `POST /api/payments/webhook` | 1200 per IP |
| `POST /api/eval/actors` | 30 per IP |
| everything else under `/api/**` | 600 per user (or per IP) |

All limits are tunable through `RATE_LIMIT_*` environment variables (see `application.yml`). Defaults are sized so the 100-rider simulator and the 2× run stay far inside every bucket (rider ping 12/min, offer poll ~130/min, orders ~12/min per customer).

### Bonus: route batching — 2 orders on one route to one rider

When a READY order is dispatched, a rider who already holds **exactly one active assignment**, still has **spare capacity** (capacity ≥ 2) and is within `batchMaxDistanceKm` (default 1.5 km) of the new pickup is *batch-eligible*: their score is multiplied by `batchBonus` (default 0.5), so a nearby batching rider is tried before a farther idle rider.

* The offer records `batch_with_order_id` (the order the rider already holds). On accept, both assignments share one `batch_id` (migration `V3__batching_and_surge.sql`).
* `GET /api/riders/{id}/route` returns the rider's current route: every active order's `PICKUP` and `DROPOFF` stop, greedily ordered from the rider's live position, with the rule that a pickup always precedes its drop-off; response includes `batch_size`, `batch_id` and `distance_from_previous_meters` per stop.
* Invariants are untouched: a batch is just two orders that each passed the same atomic capacity reservation (`FOR UPDATE` + capacity trigger + unique partial indexes). A third order is never batched onto a full rider — covered by `BatchingAndSurgeIntegrationTest`.

### Bonus: surge-aware assignment

For the order's pickup zone (a 0.01° grid cell, ≈ 1.1 km):

```
surge = clamp( waiting READY orders in the cell ÷ fresh riders in the cell , 1.0 , 3.0 )   // 2 dp
effective search radius = base × (1 + min(1, (surge − 1) / 2))                                 // up to 2× base
score = distance ÷ surge (only for riders inside the surging cell) × batchBonus (if batch-eligible)
```

The factor is stored on every offer (`rider_offers.surge_multiplier`) and logged, so ops can see when and where surge kicked in. It is deterministic (no randomness) and unit-tested in `DispatchScorerTest`; the integration test brings a single rider online while two READY orders wait and asserts the recorded factor is > 1.

| Env var | Default | Meaning |
|---|---|---|
| `DISPATCH_BATCH_ENABLED` | `true` | enable route batching |
| `DISPATCH_BATCH_MAX_DISTANCE_KM` | `1.5` | max rider→pickup distance for a second batched order |
| `DISPATCH_BATCH_BONUS` | `0.5` | score multiplier for batch-eligible riders |
| `DISPATCH_SURGE_ENABLED` | `true` | enable surge-aware assignment |
| `DISPATCH_SURGE_MAX_MULTIPLIER` | `3.0` | upper clamp of the surge factor |
| `DISPATCH_SURGE_ZONE_KM` | `1.1` | radius treated as "inside the pickup zone" |

---

## 12. Deployment (free-first)

| Piece | Service | Notes |
|---|---|---|
| App | **Render** free web service (Docker) | `render.yaml` blueprint included; Render sets `PORT`; health check `/health` |
| Postgres | **Neon** free | Use the pooled endpoint; `DB_POOL_SIZE=10` on free tier |
| Redis | **Upstash** free | TLS URL (`rediss://…`); Lettuce handles TLS from the URL |
| AI | **Gemini API** free key | Set `GEMINI_API_KEY`; if absent, support answers use the grounded fallback |
| Source | GitHub (public) | Push the repo; Render auto-deploys |

### Step-by-step

1. Push this repository to a public GitHub repo. **Done — https://github.com/Mohit-R-04/tomato-live (branch `master`).**
2. Neon → create project → copy the JDBC URL (`?sslmode=require`) → set `DATABASE_URL`, `DB_USER`, `DB_PASSWORD` on Render. **Done — Neon project `tomato-live-asia`, Singapore (`aws-ap-southeast-1`).**
3. Upstash → create Redis DB → copy `rediss://…` → set `REDIS_URL`. **Done — Upstash `tomato-live`, Mumbai (`ap-south-1`), TLS enabled.**
4. Render → Docker web service `tomato-live`, Singapore, Free plan, health check `/health`, with `EVAL_MODE=true` and `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`. **Done — https://tomato-live-6udm.onrender.com.**
5. **Done — `GEMINI_API_KEY` is configured on Render** with `GEMINI_MODEL=gemini-3.5-flash-lite` (`gemini-2.0-flash` is retired by the Gemini API). Without a key, `/api/support/ask` answers with `source: "fallback"` from the same tools.
6. Verify: `curl https://tomato-live-6udm.onrender.com/health`, open `/docs`, call `POST /api/eval/actors`.

### Live deployment verification

Verified against **https://tomato-live-6udm.onrender.com** (not locally), on the build currently serving traffic (`f131352`, 2026-12-25):

| Check | Result |
|---|---|
| `GET /health` | 200 `{"status":"UP"}` |
| `GET /v3/api-docs` | 200 |
| `GET /docs` | 302 → `/swagger-ui/index.html` |
| `POST /api/eval/actors` | 200 (real users/profiles + JWTs, riders placed online) |
| `POST /api/orders` + `Idempotency-Key` | 201, replay 200 same id, changed payload 409 `IDEMPOTENCY_KEY_REUSED` |
| Payment webhook | stale/forged 401, signed event `processed`, replay `duplicate`, order `PAID` |
| Dispatch via Postgres queue | offer to nearest rider in 0.7–3.1 s across runs on a free instance |
| Offer accept | 200, `rider_id` set, open offers empty after accept |
| SSE `/api/orders/{id}/track` over Cloudflare/Render | 200 `text/event-stream`, `snapshot` → `location` + `eta` → `status` → stream closes on `DELIVERED` |
| `POST /api/support/ask` | 200 answer from **Gemini** (`source: "gemini"`), grounded in tool calls: "Where is my order?" → getOrderDetails + getRiderLocation + calculateETA; "Why is it late?" → getOrderDetails + getDelayReason; "What did I order…" → getOrderDetails |
| Bonus: rate limiting (live) | 31st login from one `X-Forwarded-For` IP → `429 RATE_LIMITED` with `Retry-After: 2`, `X-RateLimit-Limit: 30`, `X-RateLimit-Remaining: 0`; another IP unaffected (401, remaining 29); `/health` untouched |
| Bonus: route batching + route (live, 8/8 checks) | capacity-2 rider: order A offered and accepted; nearby order B **batched to the same rider** and accepted; `GET /api/riders/{id}/route` → `batch_size: 2`, shared `batch_id`, 4 stops `1:PICKUP 2:PICKUP 3:DROPOFF 4:DROPOFF`; batched order carries the same `rider_id`; route empty after both delivered |

**Measured latency on the live free instance** (client in India → Cloudflare → Render Singapore 0.1 CPU → Neon Singapore / Upstash Mumbai; medians of repeated calls): `/health` 111 ms · `GET /api/riders/{id}/offers` 109 ms · `GET /api/orders/{id}` 313 ms · `POST /api/orders` 256 ms · `POST /api/riders/{id}/location` ~0.9 s (dominated by the cross-region Redis round trip; the three Redis writes share one pipeline round trip). Dispatch offer observed 0.76–2.8 s after READY across runs on the free CPU (includes the smoke client's 400 ms poll interval).

**30/30 checks passed** with the scripted end-to-end smoke test ([scripts/prod-smoke.mjs](scripts/prod-smoke.mjs)), run against the live deployment on the build currently serving traffic:

```bash
node scripts/prod-smoke.mjs https://tomato-live-6udm.onrender.com
```

It creates one disposable actor set (1 rider, 1 restaurant, 2 customers) and one order, drives it to `DELIVERED`, and checks: health, actors, ping 202, create 201 (`total 450`), replay 200 same id, payload reuse 409, cross-customer 403, pre-payment ACCEPTED 409, stale webhook 401, signed webhook `processed`, order `PAID`, replayed webhook `duplicate`, ACCEPTED, READY, dispatch offer, accept (assignment created, `rider_id` set, offers empty), SSE stream open + `snapshot` + `location` + `eta` + `PICKED_UP` + `DELIVERED` + stream close, support answer from tools, final `DELIVERED`, terminal 409.

### Keeping the free instance warm (no cold starts)

Render spins a Free web service down after **15 minutes with no inbound traffic** ([docs](https://render.com/docs/free)). The fix is a tiny external request on a shorter interval: any HTTP hit counts as traffic and resets the idle timer. Measured on this service: a cold start takes **~3–4 minutes** (the first request triggers wake-up; Spring Boot then boots on the 0.1-CPU free instance and answers `502` until it is healthy).

**Included and live: GitHub Actions keep-alive** — `.github/workflows/keep-alive.yml` runs on `cron: '*/5 * * * *'` (plus manual `workflow_dispatch`) and does `GET /health` with up to 8 attempts (60 s timeout, 20 s apart — ~10 minutes total), so a run that lands on a spun-down instance waits through the whole boot and fails loudly only if it never comes back. GitHub's minimum cron granularity is 5 minutes, and 5 minutes leaves two missed runs of margin under the 15-minute idle window. Verified by manually dispatching the workflow (run history: `gh run list --workflow=keep-alive.yml`): a dispatch that hit a spun-down instance saw `502` for ~3 minutes while it booted, then `200`; a later dispatch on the warm instance got `200` on the first attempt.

```bash
gh workflow run keep-alive.yml          # trigger one ping now
gh run list --workflow=keep-alive.yml   # check results (each run logs HTTP code + response time)
```

Alternatives if GitHub Actions is not suitable (any one is enough):

| Option | How | Notes |
|---|---|---|
| `cron-job.org` / UptimeRobot (free) | Monitor `https://tomato-live-6udm.onrender.com/health` every 5 min | Runs outside GitHub; account signup needed |
| Any always-on machine | `node scripts/keep-alive.mjs` (loops every 10 min) or `node scripts/keep-alive.mjs --once` from cron / Task Scheduler | Included in the repo; exit code 1 on failure |
| Render paid instance | Upgrade off Free | No idle spin-down at all; removes the 750-hour cap |

**Free instance-hours budget (important):** a Render workspace gets **750 free instance hours per calendar month**, and a running (not spun-down) service consumes them continuously; exhausting them pauses every Free web service in the workspace until the 1st. A month is ~730 hours, so keeping this one service awake 24/7 uses almost the whole budget (~20 h left for deploys/restarts) and leaves nothing for a second free service. If you share the workspace or want headroom, restrict the pings to a window — e.g. every 5 minutes only during 08:00–23:00 IST by changing the cron to `*/5 2-17 * * *` (UTC) — and accept a cold start outside it.

Other caveats: GitHub pauses scheduled workflows in a public repo after **60 days of no repository activity** (re-enable from the Actions tab, or push any commit); GitHub can delay a scheduled run by a few minutes at peak times (the 5-minute cadence absorbs that); Render can still restart a free instance at any time (deploys, maintenance) regardless of pings.

### Free-tier limitations (honest notes)

* **Render build network:** Render's shared builders are intermittently rate-limited by Maven Central (HTTP 429), so the Dockerfile points Maven at Google's full Central mirror (`docker/settings.xml`) and retries, falling back to default Central on the last attempt; it also builds in a single pass with `-Dmaven.test.skip=true` so test-scope artifacts are never fetched during an image build.
* **Render free instances sleep** after ~15 minutes without inbound traffic; the first request afterwards takes **~3–4 minutes** to cold start on this service (webhooks/SSE during sleep fail until it wakes). **Mitigated: a GitHub Actions keep-alive pings `/health` every 5 minutes** — see "Keeping the free instance warm" below.
* Free Render has **512 MB RAM**; the Dockerfile defaults to `MaxRAMPercentage=70` and Serial GC so the Spring Boot process fits. Postgres/Redis are external, so only the JVM lives in that 512 MB.
* **Neon free** suspends computes when idle; first query after suspend has a short wake-up. Connection limits are low → `DB_POOL_SIZE=10`.
* **Upstash free** has a monthly command budget; the simulation and live pings consume commands (2 per ping). Riders' 5 s pings are the dominant consumer.
* **Gemini free tier** has per-minute request limits; the support endpoint returns the deterministic fallback on quota errors/timeouts.
* SSE connections are in-memory per instance; the free plan runs one instance, so no cross-instance fan-out is needed. Running more than one instance would require shared pub/sub for tracking (see ARCHITECTURE.md §11).

---

## 13. Test login credentials

| Role | Email | Password | Notes |
|---|---|---|---|
| Admin | `admin@tomato.live` | `Admin@12345` | Overridable with `ADMIN_EMAIL` / `ADMIN_PASSWORD`; seeded on first boot |
| Evaluator actors | `eval-rider-<batch>-N@eval.tomato.local` etc. | `EvalPass123!` | Created by `POST /api/eval/actors`; use the returned JWT directly |

No other accounts are pre-seeded. Register your own with `POST /api/auth/register`.

---

## 14. Feature status

| Requirement | Status | Evidence |
|---|---|---|
| M1 Auth, roles, validation, error format | ✅ | `auth/`, `SecurityConfig`, `GlobalExceptionHandler`, `OrderLifecycleIntegrationTest` |
| M2 State machine + idempotent orders | ✅ | `OrderStatus`, `OrderService`, `OrderStatusTest`, lifecycle + webhook tests |
| M3 Rider locations, offline detection | ✅ | `rider/`, Redis GEO + heartbeat, `RiderOfflineScheduler` |
| M4 Async dispatch, offers, capacity, races, crash recovery | ✅ | `dispatch/`, `PostgresDispatchQueue`, `DispatchWorker`, concurrency tests |
| M5 SSE tracking + ETA | ✅ | `tracking/`, `TrackingSseIntegrationTest` |
| M6 Signed idempotent payment webhook | ✅ | `payment/`, `PaymentWebhookIntegrationTest` |
| M7 AI support with tool calls + delay classification | ✅ live-verified (`source: "gemini"`, tools called per question; deterministic grounded fallback on failure) | `support/`, `SupportAndEvalIntegrationTest` |
| Eval hooks | ✅ | `evaluation/` |
| G1 race integration tests | ✅ | `DispatchConcurrencyIntegrationTest` |
| G2 simulator (200 orders / 100 riders) | ✅ | `scripts/simulate.mjs`, `LoadSimulationTest` |
| **Bonus — rate limiting** | ✅ implemented and live-verified: token bucket per user (per IP for anonymous routes), 429 envelope + `Retry-After` + `X-RateLimit-*` headers, SSE stream exempt | `TokenBucketTest`, `RateLimitServiceTest`, `RateLimitIntegrationTest`; live check on the deployment |
| **Bonus — route batching (2 orders on one route)** | ✅ capacity-2 rider holding one active order gets a nearby second order batched onto the same route (shared `batch_id`); `GET /api/riders/{id}/route` returns the 4-stop route with pickup before drop-off; capacity still enforced | `BatchingAndSurgeIntegrationTest`, `DispatchScorerTest` |
| **Bonus — surge-aware assignment** | ✅ pickup-zone surge factor = waiting READY orders ÷ free riders in the cell, clamped [1, 3]; widens the search radius (≤ 2×) and prefers riders inside the zone; factor recorded as `rider_offers.surge_multiplier` | `DispatchScorerTest`, `BatchingAndSurgeIntegrationTest` |

---

## 15. AI usage log

**Inside the product**

* `support/` calls Gemini `generateContent` with `functionDeclarations` for `getOrderDetails`, `getRiderLocation`, `calculateETA`, `getDelayReason`. The model must call tools before answering; results are returned as `functionResponse` parts; max 4 rounds; 12 s timeout.
* Answers include `source: "gemini" | "fallback"` and the exact `tools_used` list so grounding is auditable.
* Delay classification is **not** AI — it is a deterministic rule set so ops can trust and test the labels.
* No API key is committed; `GEMINI_API_KEY` is an environment variable. With no key, the endpoint answers from the same tools with `source: "fallback"`.

**While building this project**

* AI coding assistance was used for scaffolding, code generation, test authoring and documentation drafting, under human direction.
* Every module was compiled and exercised against real PostgreSQL and Redis (Testcontainers) after implementation; `mvn test` (68 tests) and the 2-minute load simulation were run locally, and all numbers in `docs/load-simulation-results.json` come from that run.
* The Gemini live path is verified two ways: `GeminiClientTest` (9 cases) drives the real tool-calling loop against a stub Gemini HTTP server, and the deployed instance answers with `source: "gemini"` plus the exact `tools_used` for real customer questions (key configured on Render, `GEMINI_MODEL=gemini-3.5-flash-lite`; `gemini-2.0-flash` is retired by the API). If Gemini errors or exceeds its 20 s budget the endpoint returns the deterministic grounded fallback (`source: "fallback"`).

---

## 16. Known limitations

* ETA is a straight-line distance ÷ assumed speed estimate (no routing provider); every ETA payload carries `method` and a note saying so.
* SSE hub is in-process (single instance). Horizontal scale needs shared pub/sub.
* Access tokens only (no refresh/rotation), 24 h lifetime.
* Offer retries stop after 30 attempts (~90 s with 3 s backoff); the order stays `READY` unassigned and a `DISPATCH_FAILED` outbox event is recorded. There is no automatic ops dashboard built in.
* Cancellation is disallowed once an order is `PICKED_UP`.
* All three bonus items are implemented: rate limiting, route batching (max 2 orders per rider route) and surge-aware assignment (demand/supply per ~1 km grid cell). Surge supply is approximated by fresh riders in the cell (capacity is enforced later, atomically, at reservation time).

---

## Project layout

```
src/main/java/com/tomato/
├── TomatoApplication.java
├── config/            security, OpenAPI, properties, async pool, admin seeding, health, correlation id
├── auth/              users, JWT, register/login
├── customer/          customer profile
├── restaurant/        restaurant, menu, incoming orders
├── rider/             rider profile, Redis GEO store, offline sweeper
├── order/             order entity, state machine, idempotency, ports
├── dispatch/          jobs, worker, processor, offers, reservations, assignments
├── payment/           webhook verification, dedup ledger, settlement
├── tracking/          SSE hub, ETA service, listeners
├── support/           Gemini client, tools, delay classifier, fallback
├── evaluation/        actor seeding
├── infrastructure/    queue (PostgresDispatchQueue), outbox, schedulers
└── common/            exceptions, security utils, geo math
src/main/resources/
├── application.yml
└── db/migration/V1__init.sql
src/test/java/com/tomato/ …
docs/load-simulation-results.json
scripts/simulate.mjs
Dockerfile · docker-compose.yml · render.yaml · .env.example · ARCHITECTURE.md
```
