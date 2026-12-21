# Tomato — Java Full Stack Dispatch

A Java 21 API backend and responsive HTML/CSS/JavaScript operations dashboard. The exact evaluation HTTP contract is implemented, with virtual-thread handlers, a separate background dispatch worker, durable journaled transactions, efficient spatial lookup, and Server-Sent Events (SSE).

**Backend:** dependency-free Java 21 (JDK HttpServer, cryptography, file channels). No Spring Boot/Maven dependency is required; this choice was made so the build and live HTTP tests can run with the available Java toolchain. All application logic is Java; Python scripts are test and load-generation tooling only.

## Run

```sh
# Java 21 JDK (or runtime with jdk.compiler module)
sh build.sh
ENABLE_EVAL=true JWT_SECRET="$(openssl rand -hex 32)" \
  PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test sh run.sh
```

Open `http://localhost:8000/` for the frontend; `/docs` for interactive OpenAPI (Swagger UI uses a public CDN; the schema itself is served locally at `/openapi.json`); `/healthz` for worker and queue status.

The frontend demo invokes the real API: create synthetic actors and a customer order, sign the evaluation payment, transition to READY, wait for the rider offer, accept, pick up, move rider, track its ETA live, ask grounded support, then deliver. Eval flag must be enabled. The demo uses the intentionally public, brief-specified mock webhook secret; it is not a real payment provider.

`docker compose up --build` also works; supply a randomly generated `JWT_SECRET` in `.env`. The Java image build has no third-party Java dependencies.

## Deployment

Use the included `render.yaml` blueprint with Docker runtime or create a Docker web service pointing at the repository root. The starter instance and persistent disk are **paid** hosting; review the displayed cost before creating. Keep one instance running until the challenge's end date of January 31, 2027. Do not use a sleeping/ephemeral instance for durable evaluation.

| Environment | Evaluation value |
|---|---|
| PRODUCTION | true |
| ENABLE_EVAL | true |
| JWT_SECRET | randomly generated stable secret, 32+ chars |
| PAYMENT_WEBHOOK_SECRET | whsec_aiopen_r2_test |
| DATABASE_PATH | /var/data/tomato.journal (persistent mount) |
| OFFER_SECONDS | 30 |
| OFFLINE_SECONDS | 60 |
| DISPATCH_RADIUS_KM | 8 |
| RATE_LIMIT_ENABLED | true |

Optional `AI_API_KEY`, `AI_BASE_URL` (default OpenAI-compatible), `AI_MODEL` (default `gpt-4.1-mini`) enable model tool-intent selection. Without a key, local intent selection invokes the same real tools. The model cannot invent status, select arbitrary order IDs, or generate unverified answer text. No actual payment or model credentials belong in the public repository. `ADMIN_EMAIL` and `ADMIN_PASSWORD` may be set as secret environment variables on first start to bootstrap an admin. Log in to obtain a JWT; regular customers self-register.

## API contract

All endpoints return JSON except `GET /api/orders/{id}/track` (SSE) and static pages. Protected routes require `Authorization: Bearer <JWT>`. JWT has HS256, exp, iat, issuer, audience; actor role and ownership are checked. Errors use `{"error":{"code":"...","message":"..."}}`.

| Method | Path | Access |
|---|---|---|
| POST | /api/eval/actors | Only when ENABLE_EVAL |
| POST | /api/auth/register | Customer signup |
| POST | /api/auth/login | Provisioned account |
| POST | /api/admin/actors | Admin provisions roles |
| POST | /api/orders | Customer or admin, Idempotency-Key required |
| POST | /api/orders/{id}/status | Restaurant ACCEPTED/READY; assigned rider PICKED_UP/DELIVERED; scoped cancellation |
| GET | /api/orders/{id} | Owner customer/restaurant, assigned rider, admin |
| POST | /api/riders/{id}/location | That rider or admin |
| GET | /api/riders/{id}/offers | That rider or admin |
| POST | /api/riders/{id}/offers/{offerId}/accept | That rider or admin |
| GET | /api/riders/{id} | Rider online state and load |
| GET | /api/riders/{id}/route | Batch route plan |
| POST | /api/payments/webhook | Signed raw-body webhook |
| GET | /api/orders/{id}/track | Authorized SSE |
| GET | /api/orders/{id}/tracking | Same current tracking data, JSON |
| POST | /api/support/ask | Authorized order support |
| GET | /api/admin/delays | Admin operational delay classifications |
| GET | /healthz | Health |

### Exact evaluation actor hook

```sh
curl -s -X POST http://localhost:8000/api/eval/actors \
 -H 'Content-Type: application/json' \
 -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":19.075,"lng":72.877},"rider_capacity":2}'
```

Returns `{"riders":[{"id":"...","token":"...","capacity":2}],"restaurants":[{"id":"...","token":"..."}],"customers":[{"id":"...","token":"..."}]}`.

Create order (customer JWT):
```json
{"restaurant_id":"<restaurant id>","total":220,"items":[{"name":"Meal","quantity":1,"price":220}],"pickup":{"lat":19.075,"lng":72.877},"delivery":{"lat":19.081,"lng":72.885}}
```

Send a unique header `Idempotency-Key`. Same normalized body/key/customer returns the same order; conflicting body/key returns 409. Order JSON contains `id`, `status`, `total`, `payment_status`, `rider_id`, pickup and delivery. Currency amounts are stored in integer minor units. Input supports nested or flat coordinates; missing points fall back to registered actor locations.

Payment webhook exact body: `{"id":"evt-1","type":"payment.succeeded","data":{"order_id":"...","amount":220}}`. Signature `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`. The API compares HMACs in constant time, rejects timestamp drift >300 seconds and rejects forged, repeated, wrong-amount, duplicate payments. Use `python scripts/pay.py --url http://localhost:8000 --order-id "$ORDER_ID" --amount 220`.

Order state: PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED. Payment must succeed before ACCEPTED. Rider assignment must succeed before pickup. Customer may cancel before restaurant acceptance; restaurant/admin may cancel before pickup. Terminal states cannot be reversed; mock refunds are not implemented.

Rider ping every five seconds: `{"lat":19.075,"lng":72.877}`. Rider silent for 60 seconds is offline. Poll offers; exact envelope `{"offers":[{"offer_id":"...","order_id":"..."}]}`. Accept by POST; a 30-second expired offer returns 409, and worker moves to the next eligible rider. Repeating a successfully accepted offer returns its assigned order without a second effect.

### SSE and ETA

```sh
curl -N -H "Authorization: Bearer $CUSTOMER_TOKEN" http://localhost:8000/api/orders/$ORDER_ID/track
```

Full snapshots on connect and changes; `event: tracking`, `data: {...}`. Each stream emits its own monotonically increasing event ID. Reconnect gets the current snapshot, not historical pings. Keep-alive comment every 15 seconds. Status, payment, assignment, rider location, online state, and ETA change the snapshot. Terminal state closes the stream. Browser frontend uses fetch streaming with Authorization. No JWTs in query strings.

ETA is Haversine distance × 1.25 at 22 km/h plus 60 seconds per remaining pickup; for two orders, exact enumeration of all feasible pickup-before-delivery stop orders chooses the shortest shared route. For higher capacity, bounded greedy routing. Stale/missing location means null ETA rather than invented data; delivered means 0.

### Support

POST `/api/support/ask` with `{"order_id":"...","question":"why is it late?"}`. Customer can omit order ID for their latest order. Response contains `answer`, actual `status`, `eta_seconds`, `delay_reason`, `delay`, `tool_calls`. Tool output derives only from the authorized order and latest tracking data; classification distinguishes payment pending, restaurant acceptance/preparation, dispatch/offer, stale location and in transit. Completed/cancelled orders get appropriate terminal explanations. Admin can see operational reasons at `/api/admin/delays`.

## Architecture and concurrency

```mermaid
flowchart LR
  UI[HTML/CSS/JS dashboard] --> HTTP[Java virtual-thread API]
  Customer --> HTTP
  Restaurant --> HTTP
  Rider --> HTTP
  HTTP -->|transaction| Store[Single-writer domain store]
  Store -->|fsync framed journal| Disk[(Persistent volume)]
  HTTP --> Location[Latest point + spatial grid]
  Worker[Scheduled durable queue worker] --> Store
  Worker --> Location
  HTTP --> SSE[SSE gateway]
  SSE --> UI
  Support[Grounded tools] --> Store
```

- A **single monitor** is the atomic write boundary. Every journal frame contains a complete transaction. The journal frame is length-prefixed, CRC32 checked and force-written to disk **before** in-memory indexes change. Replay restores state; an incomplete final frame is discarded, and an exclusive file lock prevents two JVMs from writing the same state. The design intentionally runs on one persistent instance.
- READY and the due queue job commit in the same frame. Independent scheduled worker drains up to 50 due jobs per tick; the HTTP request never dispatches. A priority queue is reconstructed from durable jobs at startup. Reservations and jobs persist through restart.
- The same lock covers nearest selection, reservation, accept, expiry, cancellation and delivery. Maps index active assignments, pending offers, per-order offer attempts and customer order history. Pending live offers count against capacity; acceptance checks existing rider, current order state, exact expiry against server clock, freshness and current load. One order has one pending offer and one accepted rider. A late timeout acceptance cannot succeed; the subsequent offer is created by worker.
- The spatial grid indexes latest rider coordinates in roughly 1-km cells; only cells intersecting the radius are read, then exact Haversine distance sorts nearest available. The worker excludes riders without a recent ping and those recently timed out. New location writes are O(1) updates; no history of pings is retained. Locations live in memory and are intentionally offline after a JVM restart until fresh pings restore them. Orders, payments, jobs, offers and idempotency keys persist.
- SSE reads snapshots without holding the lock during network streaming or waiting. Virtual threads serve concurrent clients. The rate limiter is per-actor, single-instance token bucket; 120 burst, 30 requests/s.
- This demo uses a durable custom append-only journal, not SQL/Redis. It has no log compaction/retention policy or high availability. For sustained city production, benchmark disk latency, implement checkpoint/compaction and migrate transactional store to PostgreSQL/PostGIS for horizontal replicas. The 300-order result is a synthetic local burst, not proof of all-day production throughput.

## Build, tests, simulator

```sh
sh build.sh
python -m pip install httpx==0.28.1
python -m unittest discover -s tests -v
# With the Java server running and ENABLE_EVAL=true:
python scripts/simulate.py --url http://localhost:8000 --orders 200 --riders 100
python scripts/simulate.py --url http://localhost:8000 --orders 300 --riders 100 --timeout 120
```

The test harness executes HTTP against the real Java process, including idempotent creation races, legal transitions, forged/replay payment rejection, nearest selection, offer expiry, capacity race, online cutoff, two-order route precedence, live SSE and restart recovery. Synthetic riders ping every five seconds and complete orders quickly; this is not a real-world duration simulation.

**Local 300-order/100-rider result:** 300 assigned, 300 delivered, **0 simulation errors**, max observed rider load 2, total elapsed **34.52s**; assignment latency p50 1.650s, p95 4.009s, max 7.419s. See evidence/ for the result and direct journal audit. These numbers describe a local Java-run stress test, not a hosted benchmark.
