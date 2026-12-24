# Rubric mapping — India AI Open (Round 2)

Where each checklist area lives in the codebase, how it is proven, and what to click/open during the walkthrough.

| Area | Pts | Implementation | Proof |
|---|---|---|---|
| **API design and auth** | 10 | `auth/` (BCrypt, HS256 JWT, 4 roles), `config/SecurityConfig`, Bean Validation on every request DTO, `common/exception/GlobalExceptionHandler` (one envelope + `correlation_id`), springdoc at `/docs` + `/v3/api-docs` | `OrderLifecycleIntegrationTest#registerAndLoginWithBcrypt`, `#validationErrorsUseTheConsistentEnvelope`, `#adminCanReadAnyOrder`; live `/docs` on Render |
| **State machine and idempotency** | 15 | `order/OrderStatus` (transition table), `order/OrderService` (`FOR UPDATE` order lock, role checks, payment gate), `order/IdempotencyKeyRepository` + `UX (user_id, idem_key)`, SHA-256 request hash, READY enqueues dispatch job in the same tx | `OrderStatusTest` (16 illegal/legal edges), lifecycle test: replay 200 same id, changed payload 409 `IDEMPOTENCY_KEY_REUSED`, READY-before-ACCEPTED 409, ACCEPTED-before-payment 409 |
| **Location store** | 10 | `rider/RiderLocationStore` — Redis `GEOADD` + heartbeat `ZADD`; `GEOSEARCH BYRADIUS ASC WITHDIST WITHCOORD`; `RiderOfflineScheduler` (60 s ZRANGEBYSCORE sweep, evicts from GEO); throttled `rider_locations` snapshot (`SET NX EX 30`) | `OrderLifecycleIntegrationTest` (ping → 202, presence), dispatch tests (candidate scan only fresh riders); load sim: 2,325 pings, 0 failures |
| **Dispatch under concurrency** | 20 | `dispatch/DispatchProcessor`, `DispatchWorker`, `OfferService`, `infrastructure/queue/PostgresDispatchQueue`; partial unique indexes on pending offer / active reservation / active assignment; capacity trigger `trg_rider_capacity`; lease + attempts; expiry sweeper | `DispatchConcurrencyIntegrationTest` (8 concurrent accepts → 1 assignment; capacity-1 rider never gets 2 orders; expiry; decline → next nearest; raw SQL violations rejected); load sim 100 riders / 300 orders / 120 s: **P50 293 ms, P95 584 ms, P99 721 ms**, 0 double assignments, 0 duplicate reservations, 0 capacity violations, 0 failed jobs; **2× run (200 riders / 600 orders): 600/600 assigned, assignment P50 278 ms / P95 607 ms / P99 781 ms, engine decision latency (READY → first offer) P50 28 ms / P95 118 ms / P99 398 ms, all invariants 0** (`docs/load-simulation-results-2x.json`) |
| **Realtime tracking and ETA** | 15 | `tracking/TrackingService` (per-order SSE channel, snapshot on subscribe, `status`/`location`/`eta` events, event ids, 15 s heartbeats, cleanup, terminal close), `tracking/EtaService` (rider→dropoff straight-line ÷ 6.5 m/s, method label + note), `TrackingEventListeners` (outbox + `RiderMovedEvent`) | `TrackingSseIntegrationTest` (real SSE client: snapshot → status → location+eta → PICKED_UP → DELIVERED → EOF; 403 for other customer, 401 anonymous); `EtaCalculatorTest`; live probe over Render/Cloudflare |
| **Payment webhook** | 10 | `payment/WebhookSignatureVerifier` (HMAC-SHA256 over `t.rawBody`, constant-time, ±300 s), `payment/PaymentService` (`payment_events` PK dedup, amount + order validation, `payments` row, order `PAID`), `OrderService` gate | `WebhookSignatureVerifierTest` (8 cases), `PaymentWebhookIntegrationTest` (forged 401, tampered 401, stale 401 `SIGNATURE_EXPIRED`, replayed duplicate, second event id not reprocessed, amount mismatch ignored) |
| **AI support** | 10 | `support/GeminiClient` (function-calling loop, 4 rounds, 12 s per call + 20 s total budget, one retry on 429/5xx, model parts echoed verbatim), `support/OrderToolService` (4 tools), `support/SupportService` (ownership, tool calls bound to the authorised order, question-aware grounded fallback), `support/DelayClassifier` (5 labels, rule-based) | `GeminiClientTest` (9 cases against a stub Gemini server: request contract, thoughtSignature echo, functionResponse, retry, 404 no-retry, budget, unconfigured), `SupportAndEvalIntegrationTest` (real status, `tools_used`, persisted delay reason, 403/401), `DelayClassifierTest` (8 cases); **live deployment returns `source: "gemini"` for "Where is my order?", "Why is it late?", "What did I order…"** (key configured on Render, model `gemini-3.5-flash-lite`) |
| **Engineering** | 10 | Flyway migration with constraints & trigger, 52 tests on real Postgres 16 + Redis 7 (Testcontainers), Dockerfile (multi-stage, non-root, `MaxRAMPercentage`), `docker-compose.yml`, `render.yaml`, README + ARCHITECTURE with diagrams, load-test JSON | `mvn test` → 52/52; `mvn test -Pload-tests`; live Render deployment with `/health` |
| **Bonus** | +30 | Not implemented (no batching, no surge pricing, no rate limiting) — stated honestly in README §14 | — |

## Contract items the evaluator checks literally

| Requirement | Where | Notes |
|---|---|---|
| `POST /api/orders` + `Idempotency-Key` | `OrderController` | Optional header; when present it is honoured |
| `POST /api/orders/:id/status` | `OrderController` | Body `{"status": "ACCEPTED"}` |
| `POST /api/riders/:id/location` | `RiderController` | Body `{"lat":..,"lng":..}`, 202 |
| `POST /api/riders/:id/offers/:offerId/accept` | `RiderOfferController` | 200 / 409 `OFFER_EXPIRED` |
| `GET /api/orders/:id`, `GET /api/orders/:id/track` | `OrderController`, `TrackingController` | Order JSON always includes `id`, `status`, `total` |
| `POST /api/eval/actors` | `EvalController` | Exact response: `{riders:[{id,token,capacity}], restaurants:[{id,token}], customers:[{id,token}]}`; needs `EVAL_MODE=true` |
| `GET /api/riders/:id/offers` | `RiderOfferController` | Exact response: `{offers:[{offer_id, order_id}]}` |
| `POST /api/payments/webhook` | `PaymentController` | `X-Signature: t=…,v1=…`, secret from `PAYMENT_WEBHOOK_SECRET` (set to `whsec_aiopen_r2_test` on Render) |
| `POST /api/support/ask` | `SupportController` | Body `{order_id, question}` |
| `/docs` | springdoc | 302 → Swagger UI |

All JSON is `snake_case` globally (`spring.jackson.property-naming-strategy: SNAKE_CASE`).
