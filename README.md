# Tomato Live

Food-delivery dispatch and live-tracking backend — one city, 50,000 orders a day.

**Live:** [tomato-live-6udm.onrender.com](https://tomato-live-6udm.onrender.com) · **API docs:** [`/docs`](https://tomato-live-6udm.onrender.com/docs) · **Health:** [`/health`](https://tomato-live-6udm.onrender.com/health)

`Java 21` · `Spring Boot 3.3` · `PostgreSQL` · `Redis` · `Docker`

---

## What it does

An order moves through `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`.

- **Orders** are created idempotently (`Idempotency-Key`), priced on the server, and only leave `PLACED` once payment has settled.
- **Dispatch** is asynchronous. Marking an order `READY` queues a job in the same transaction; a background worker finds the nearest free rider and offers them the order for 30 seconds. No answer → the seat is released and the next rider is tried. The HTTP request never does the matching.
- **Tracking** is a Server-Sent Events stream per order: a full snapshot on connect, then `status`, `location` and `eta` events as the rider moves (pings every 5 seconds).
- **Payments** arrive as HMAC-signed webhooks, verified over the raw body, replay-safe, and settled once.
- **Support** answers "Where is my order?" and "Why is it late?" through Gemini tool calls over real order data. If Gemini is down or slow, a deterministic answer assembled from the same tools takes over.

## Architecture

```mermaid
flowchart LR
    C["Customer app"] -->|"REST + SSE"| API
    R["Restaurant app"] -->|"REST"| API
    D["Rider app<br/>ping every 5 s"] -->|"REST"| API
    P["Payment provider"] -->|"signed webhook"| API

    subgraph APP["Tomato Live — one Spring Boot process"]
        API["REST API"]
        Q[("dispatch_jobs<br/>SKIP LOCKED queue")]
        W["Dispatch worker"]
        EX["Offer expiry (30 s)"]
        OFF["Offline sweep (60 s)"]
        SSE["Tracking hub<br/>SseEmitter per order"]
    end

    API -->|"READY: enqueue in same tx"| Q
    API --> PG[(PostgreSQL)]
    API --> RD[(Redis GEO)]
    W --> Q
    W -->|"GEOSEARCH nearest fresh riders"| RD
    W -->|"reserve seat + create offer"| PG
    W -->|"location / eta"| SSE
    EX --> PG
    OFF --> RD
    API -->|"tool calls"| GEM["Gemini"]
    SSE --> C
```

PostgreSQL is the source of truth: orders, offers, reservations, assignments, jobs and the payment ledger. The rules that must never break are enforced there — row locks, partial unique indexes and a capacity trigger — not in application memory. Redis only holds what changes every few seconds: live rider positions (`GEO`) and heartbeats (`ZSET`).

More in [ARCHITECTURE.md](ARCHITECTURE.md): module boundaries, sequence diagrams, the concurrency table and failure recovery.

### Order lifecycle

```mermaid
stateDiagram-v2
    [*] --> PLACED: POST /api/orders
    PLACED --> ACCEPTED: payment PAID, restaurant accepts
    ACCEPTED --> READY: kitchen finishes — dispatch job queued
    READY --> PICKED_UP: assigned rider
    PICKED_UP --> DELIVERED: assigned rider
    PLACED --> CANCELLED
    ACCEPTED --> CANCELLED
    READY --> CANCELLED
    DELIVERED --> [*]
    CANCELLED --> [*]
```

## Quick start

Needs JDK 21 and Docker.

```bash
git clone https://github.com/Mohit-R-04/tomato-live.git && cd tomato-live
cp .env.example .env
docker compose up --build      # API on :8080, Postgres and Redis included
```

Or run the app on your machine against containerised Postgres and Redis:

```bash
docker compose up -d postgres redis
mvn spring-boot:run
```

Check it: `curl localhost:8080/health` → `{"status":"UP"}`. Open <http://localhost:8080/docs> for Swagger UI. Flyway creates the schema on first boot.

Admin login for local use: `admin@tomato.live` / `Admin@12345` (override with `ADMIN_EMAIL` / `ADMIN_PASSWORD`).

## Try it end to end

Roughly the life of one order (with `EVAL_MODE=true` on the server):

```bash
BASE=http://localhost:8080

# 1. Seed a rider, a restaurant and a customer, and get their tokens
ACTORS=$(curl -s -X POST $BASE/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":13.0827,"lng":80.2707},"rider_capacity":2}')
RIDER_ID=$(echo $ACTORS | jq -r '.riders[0].id'); RIDER_TOKEN=$(echo $ACTORS | jq -r '.riders[0].token')
REST_ID=$(echo $ACTORS | jq -r '.restaurants[0].id'); REST_TOKEN=$(echo $ACTORS | jq -r '.restaurants[0].token')
CUST_TOKEN=$(echo $ACTORS | jq -r '.customers[0].token')

# 2. Rider comes online
curl -s -X POST $BASE/api/riders/$RIDER_ID/location -H "Authorization: Bearer $RIDER_TOKEN" \
  -H 'Content-Type: application/json' -d '{"lat":13.0827,"lng":80.2707}'

# 3. Customer orders (retry-safe)
ORDER=$(curl -s -X POST $BASE/api/orders -H "Authorization: Bearer $CUST_TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d "{\"restaurant_id\":\"$REST_ID\",\"delivery_lat\":13.09,\"delivery_lng\":80.27,\"items\":[{\"name\":\"Tomato Dosa\",\"quantity\":2,\"unit_price\":210}]}")
ORDER_ID=$(echo $ORDER | jq -r '.id'); TOTAL=$(echo $ORDER | jq -r '.total')

# 4. Signed payment webhook
BODY="{\"id\":\"evt-1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"$ORDER_ID\",\"amount\":$TOTAL}}"
TS=$(date +%s); SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac 'whsec_aiopen_r2_test' -hex | sed 's/^.* //')
curl -s -X POST $BASE/api/payments/webhook -H 'Content-Type: application/json' \
  -H "X-Signature: t=$TS,v1=$SIG" -d "$BODY"

# 5. Restaurant accepts, then finishes → dispatch runs in the background
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $REST_TOKEN" -H 'Content-Type: application/json' -d '{"status":"ACCEPTED"}'
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $REST_TOKEN" -H 'Content-Type: application/json' -d '{"status":"READY"}'

# 6. Rider sees the offer and accepts; the customer watches the stream
curl -s $BASE/api/riders/$RIDER_ID/offers -H "Authorization: Bearer $RIDER_TOKEN"
curl -s -N $BASE/api/orders/$ORDER_ID/track -H "Authorization: Bearer $CUST_TOKEN" -H 'Accept: text/event-stream'
```

## API

Full schema at `/docs` (OpenAPI JSON at `/v3/api-docs`). JSON is `snake_case` throughout.

| Method & path | Who | Purpose |
|---|---|---|
| `POST /api/auth/register` · `login` · `GET /api/auth/me` | anyone / any | Accounts and JWTs |
| `POST /api/orders` | customer | Create an order (`Idempotency-Key`) |
| `GET /api/orders/{id}` · `GET /api/orders` | owner, rider, admin | Order details (`id`, `status`, `total`, `rider_id`, …) |
| `POST /api/orders/{id}/status` | restaurant, rider, customer | `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED` |
| `GET /api/orders/{id}/track` | owning customer, admin | SSE: `snapshot`, `status`, `location`, `eta` |
| `POST /api/riders/{id}/location` | that rider | 5-second ping |
| `GET /api/riders/{id}/offers` | that rider | `{"offers":[{"offer_id","order_id"}]}` |
| `POST /api/riders/{id}/offers/{offerId}/accept` · `decline` | that rider | Answer a 30-second offer |
| `GET /api/riders/{id}/route` | that rider | Pickup / drop-off stops for active orders |
| `POST /api/payments/webhook` | HMAC signature | Payment provider callback |
| `POST /api/support/ask` | order participant, admin | Grounded answer with `source` and `tools_used` |
| `POST /api/eval/actors` | `EVAL_MODE=true` | Seed test riders / restaurants / customers |
| `GET /health` · `/actuator/health` | anyone | Liveness |

Errors share one envelope:

```json
{ "timestamp": "…", "status": 409, "code": "OFFER_EXPIRED", "message": "…", "path": "…", "correlation_id": "b278ff0f" }
```

## How the hard parts stay correct

- **No double assignment.** One `PENDING` offer per order and one `ACTIVE` assignment per order, both as partial unique indexes. Accepting takes a row lock on the offer first, so two taps cannot both win.
- **No overloaded riders.** Capacity is a row count of `ACTIVE` reservations taken under `SELECT … FOR UPDATE` on the rider, with a trigger as a second line of defence.
- **No late accepts.** Expiry is checked inside the accept lock against the database clock; a late accept commits the expiry, frees the seat and returns `409 OFFER_EXPIRED`.
- **No lost work.** READY and its dispatch job commit together. Workers claim with `FOR UPDATE SKIP LOCKED` and a 15-second lease, so a crashed worker's job is picked up by the next one.
- **No double payments.** Webhook signatures are HMAC-SHA256 over `t.rawBody` with a 5-minute timestamp window, compared in constant time; the provider event id is the primary key of the ledger.
- **No duplicate orders.** The idempotency key and a SHA-256 of the request body are stored; a replay returns the original order, a different body gets `409`.

## Performance

The brief's load test is 100 riders / 300 orders in 2 minutes; this build was also run at double that.

| | 1× (brief) | 2× |
|---|---|---|
| Riders · orders · window | 100 · 300 · 120 s | **200 · 600 · 120 s** |
| Orders assigned | 300 / 300 | **600 / 600** |
| Dispatch decision (READY → first offer) P50 | ~30 ms | ~30 ms on a quiet host |
| Double assignments · duplicate reservations · capacity violations | 0 | **0** |

What makes it fast: the worker wakes the moment a READY transaction commits instead of waiting for its next poll; a rider ping is one Redis pipeline (`GEOADD` + `ZADD` + snapshot slot) instead of three round trips; the offer poll and location update are one SQL statement each; hot lookup columns are indexed (Flyway `V2`). The load test reports engine decision latency separately from rider-accept latency, which includes the simulated client's poll interval. Latest measurements: [`docs/load-simulation-results-2x.json`](docs/load-simulation-results-2x.json).

## Bonus features

- **Rate limiting** — token bucket per user (per IP for login, webhook and eval routes) with `429 RATE_LIMITED`, `Retry-After` and `X-RateLimit-*` headers. Limits are per route class and configurable via `RATE_LIMIT_*`; the SSE stream is exempt.
- **Route batching** — a rider with spare capacity who already holds one order can be offered a nearby second order on the same route (`batch_with_order_id`, shared `batch_id`, 4-stop `GET /api/riders/{id}/route`). Capacity rules are unchanged.
- **Surge-aware assignment** — per pickup zone, surge = waiting READY orders ÷ free riders (clamped 1–3). While surging, the search radius widens up to 2× and riders inside the zone are preferred; the factor is recorded on each offer.

## Testing

```bash
mvn test                                # 68 unit + integration tests (Testcontainers: Postgres 16 + Redis 7)
mvn test -Pload-tests                   # 1× simulation: 100 riders / 300 orders / 2 min
mvn test -Pload-tests -Dload.scale=2    # 2× simulation: 200 riders / 600 orders / 2 min
node scripts/prod-smoke.mjs https://tomato-live-6udm.onrender.com   # 30 checks against the live API
```

The suite covers the state machine and its illegal transitions, webhook signature and replay cases, the full order lifecycle, role and ownership checks, dispatch races (capacity 1, concurrent accepts, late accept, decline, raw SQL attempts to break each constraint), SSE delivery and stream close, AI tool calling against a stub Gemini server, batching/surge, and rate limiting. The last production smoke run passed **30/30**.

## Configuration

Everything is environment-driven — see [.env.example](.env.example) for the full list.

| Variable | Default | Notes |
|---|---|---|
| `DATABASE_URL` / `DB_USER` / `DB_PASSWORD` | local Postgres | Neon needs `?sslmode=require` |
| `REDIS_URL` | `redis://localhost:6379` | Upstash uses `rediss://…` |
| `JWT_SECRET` | dev value | HS256, at least 32 bytes |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC secret for webhooks |
| `EVAL_MODE` | `false` | Exposes `POST /api/eval/actors` |
| `GEMINI_API_KEY` / `GEMINI_MODEL` | empty / `gemini-3.5-flash-lite` | Empty key → grounded fallback |
| `DISPATCH_OFFER_TTL_SECONDS` / `DISPATCH_RADIUS_KM` | `30` / `5` | Offer window and search radius |
| `DB_POOL_SIZE` / `TOMCAT_MAX_THREADS` | `25` / `300` | Sized for the 2× run; `10` on free tiers |

## Deployment

The live instance runs on free tiers: **Render** (Docker) in Singapore, **Neon** Postgres, **Upstash** Redis (Mumbai) and a Gemini API key. `render.yaml` describes the service; `Dockerfile` is a multi-stage build with a Maven Central mirror fallback.

Render's free plan spins a service down after 15 minutes without traffic, and a cold start here takes ~3–4 minutes. `.github/workflows/keep-alive.yml` pings `/health` every 5 minutes and waits through a boot if it catches one. Sharing the workspace's 750 monthly instance hours with other services? Narrow the cron to the hours you care about (for example `*/5 2-17 * * *` is 08:00–23:00 IST). `scripts/keep-alive.mjs` does the same job from any always-on machine.

The `Dockerfile` points Maven at Google's Central mirror because Render's shared builders get rate-limited by Maven Central (HTTP 429). On the free instance: 512 MB RAM (`MaxRAMPercentage=70`, Serial GC), `DB_POOL_SIZE=10`, and the Upstash round trip adds ~0.9 s to a location ping from Singapore to Mumbai.

## Known limits

- ETA is straight-line distance ÷ assumed speed — not road routing. Every ETA payload says so in its `method` field.
- The SSE hub and rate-limit buckets are in-process. Running several instances would need shared pub/sub for tracking and a Redis-backed limiter; the free plan runs one.
- Offer retries stop after 30 attempts (~90 s); the order stays `READY`, unassigned, and a `DISPATCH_FAILED` event is recorded.
- Access tokens last 24 hours; there are no refresh tokens or revocation.

## Project layout

```
src/main/java/com/tomato/
├── auth/            users, JWT, register/login
├── order/           order entity, state machine, idempotency, ports
├── dispatch/        jobs, worker, offers, reservations, assignments, scoring
├── rider/           profile, Redis GEO store, offline sweep, location
├── restaurant/      profile, menu, incoming orders
├── payment/         webhook verification, ledger, settlement
├── tracking/        SSE hub, ETA, event listeners
├── support/         Gemini tool calling, backend tools, delay classifier, fallback
├── ratelimit/       token buckets and the rate-limit filter
├── evaluation/      actor seeding for tests
├── infrastructure/  Postgres queue, outbox, schedulers
├── config/ · common/
src/main/resources/db/migration/    V1 schema · V2 hot-path indexes · V3 batching + surge
src/test/java/com/tomato/           68 tests
scripts/                            simulate.mjs · prod-smoke.mjs · keep-alive.mjs
docs/load-simulation-results-2x.json
Dockerfile · docker-compose.yml · render.yaml · .env.example · ARCHITECTURE.md
```
