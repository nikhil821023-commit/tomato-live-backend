# Architecture

## Overview

Tomato Live is one Spring Boot application split into modules. **PostgreSQL decides** every question that must stay correct under concurrency: who owns an order, how many orders a rider carries, whether a payment was processed. **Redis hurries**: it holds rider positions, the dispatch queue and live-update messages, all of which are fast-changing and can be rebuilt. Dispatch never runs inside an HTTP request.

```mermaid
flowchart LR
  C[Customer] -->|create order, track, ask support| API[Spring Boot API]
  R[Restaurant] -->|status READY| API
  P[Payment provider] -->|signed webhook| API
  D[Rider app] -->|location ping, offers, accept| API

  API -->|orders, offers, payments, capacity| PG[(PostgreSQL)]
  API -->|GEOADD, last-seen| RD[(Redis)]
  API -->|enqueue order id| Q[[dispatch:queue]]
  Q --> W[Dispatch workers: 4 threads]
  W -->|GEOSEARCH nearest riders| RD
  W -->|lock, filter, create offer| PG
  S[Sweepers: expiry 1s, reconciler 3s, offline 10s] --> PG
  S --> Q
  API -->|publish events| PS{{Redis pub/sub}}
  PS --> HUB[Tracking hub]
  HUB -->|SSE| C
  API -->|read-only tools| LLM[LLM, optional]
```

## Modules

| Module | Responsibility |
|---|---|
| `auth` | JWT, four roles, registration and login, admin seeding |
| `orders` | state machine, idempotent creation, audit trail |
| `payments` | HMAC-verified webhook, replay protection |
| `location` | pings into Redis GEO, nearest-rider query, offline sweeper |
| `dispatch` | queue, workers, offers, atomic accept, expiry, reconciler |
| `tracking` | SSE hub, ETA calculation |
| `support` | grounded AI support, delay classifier, ops view |
| `eval` | evaluation hook, enabled by `EVAL_ENABLED=true` |
| `common` | error model, global exception handling |

Modules communicate through Spring application events: `OrderStatusChangedEvent`, `OfferCreated`, `OrderAssigned`, `RiderLocationUpdatedEvent`. This keeps coupling low and marks the seams where a module could later be split out.

## Life of an order

1. **Create.** `POST /api/orders` with an `Idempotency-Key`. The order is inserted as `PLACED`. A unique `(customer_id, idempotency_key)` makes retries safe.
2. **Pay.** The signed webhook is verified, the provider's event id is stored once, the order becomes paid, and `PLACED → ACCEPTED`.
3. **Ready.** The restaurant sets `READY`. After the transaction commits, the order id is pushed onto the Redis queue.
4. **Offer.** A worker locks the order, finds nearby online riders in Redis, locks those rider rows, filters by capacity in SQL, and inserts a `PENDING` offer that expires in 30 seconds.
5. **Accept.** The rider accepts in one transaction: lock the order, claim the offer, take a capacity slot, assign the order.
6. **Track.** Rider pings update Redis and flow through pub/sub to the tracking hub, which pushes location and a recomputed ETA to the customer's SSE stream.
7. **Deliver.** `PICKED_UP`, then `DELIVERED`. On delivery or cancellation the rider's `active_load` is decremented in the same transaction, and the stream closes.

```mermaid
sequenceDiagram
  participant Rest as Restaurant
  participant API
  participant Q as Redis queue
  participant W as Worker
  participant PG as PostgreSQL
  participant RD as Redis GEO
  participant Rider
  Rest->>API: status READY
  API->>PG: update order, commit
  API->>Q: push order id (after commit)
  W->>Q: pop
  W->>PG: lock order
  W->>RD: GEOSEARCH nearby riders
  W->>PG: lock riders by id, filter capacity
  W->>PG: insert PENDING offer (30 s)
  Rider->>API: GET offers
  Rider->>API: accept offer
  API->>PG: lock order, claim offer, take slot, assign order (one transaction)
  API-->>Rider: 200, or 410 expired, or 409 at capacity
```

## Data model

### PostgreSQL

| Table | Key columns | Notes |
|---|---|---|
| `users` | `id`, `name`, `email`, `password_hash`, `role`, `lat`, `lng`, `capacity`, `active_load`, `created_at` | all actors. Riders use `capacity` and `active_load`; `CHECK (capacity >= 1 AND active_load >= 0 AND active_load <= capacity)`. Evaluation actors have no email or password. |
| `orders` | `id`, `customer_id`, `restaurant_id`, `rider_id`, `status`, `total`, `paid`, `delivery_lat`, `delivery_lng`, `idempotency_key`, `request_hash`, `version`, `created_at`, `updated_at` | unique `(customer_id, idempotency_key)`; indexes on status, rider, restaurant |
| `order_items` | `order_id`, `name`, `quantity`, `unit_price` | line items |
| `order_events` | `id`, `order_id`, `from_status`, `to_status`, `actor_id`, `created_at` | audit trail; also used to explain delays |
| `payment_events` | `id` (provider event id, primary key), `type`, `order_id`, `amount`, `received_at` | the primary key is the replay protection |
| `dispatch_offers` | `id`, `order_id`, `rider_id`, `status`, `offered_at`, `expires_at`, `responded_at` | status is `PENDING`, `ACCEPTED`, `EXPIRED`, `DECLINED` or `CANCELLED`; partial unique indexes allow one `PENDING` and one `ACCEPTED` offer per order |

Schema changes are Flyway migrations V1 to V5.

### Redis

| Key or channel | Type | Purpose |
|---|---|---|
| `riders:geo` | GEO set | latest rider positions |
| `riders:lastseen` | sorted set (score = ping time in ms) | online detection with a 60 s window |
| `dispatch:queue` | list | order ids waiting for dispatch |
| `dispatch:enq:<orderId>` | string, 3 s TTL | stops the reconciler re-queueing the same order every tick |
| `tracking:location`, `tracking:order` | pub/sub | fan-out to SSE connections on every instance |

## Concurrency design

**Lock ordering:** Dispatch locks the order first, then candidate rider rows in ascending ID order. Offer acceptance locks the order first, then the offer, then the rider while claiming capacity. These paths do not acquire an order lock after holding a rider lock.


**Accept is one transaction of conditional updates.** The database decides who wins. The following SQL illustrates the database guards used by the acceptance flow:

```sql
SELECT id FROM orders WHERE id = :order FOR UPDATE;
UPDATE dispatch_offers SET status='ACCEPTED' WHERE id=:offer AND rider_id=:rider
   AND status='PENDING' AND expires_at > clock_timestamp();
UPDATE users SET active_load = active_load + 1
   WHERE id=:rider AND role='RIDER' AND active_load < capacity;
UPDATE orders SET rider_id=:rider WHERE id=:order AND status='READY' AND rider_id IS NULL;
```

If any statement matches no row, the transaction rolls back. Under PostgreSQL's default READ COMMITTED isolation, an `UPDATE` that meets a locked row waits and then re-evaluates its `WHERE` against the new committed version, which is why a guarded `UPDATE` is safe without SERIALIZABLE.

**Layers of protection**

| Layer | Stops |
|---|---|
| order row lock | interleaved accept, dispatch, cancel and status changes on one order |
| conditional offer claim, using the database clock | double accept; late accept |
| conditional capacity update | a rider carrying more than capacity |
| conditional assignment | two riders on one order |
| single transaction | half-finished states |
| partial unique indexes and CHECK constraint | bugs or code paths that skip the locks |

**Offers are a soft reservation.** A rider is offerable only if `active_load` plus live pending offers is below `capacity`, and dispatch locks the candidate riders (by id) before that check so parallel workers cannot over-offer one rider. The hard guarantee remains the atomic update at accept time. A rider who loses a capacity race receives `409 RIDER_AT_CAPACITY`. The order remains eligible for dispatch recovery through the queue/reconciliation mechanism.

**Capacity release.** A listener inside the status-change transaction decrements `active_load` when an order reaches `DELIVERED` or `CANCELLED`, guarded by `active_load > 0`. Each order reaches a final state once, so a slot is never released twice.

**Expiry uses the database clock** (`clock_timestamp()`), so application clock skew cannot change what "expired" means.

## Failure handling

| Failure | Result | Recovery |
|---|---|---|
| queue push fails after commit | order stays READY | reconciler re-queues within 3 s |
| worker crashes mid-dispatch | transaction rolls back, no offer | reconciler re-queues |
| Redis restarts | positions and queue may be lost | riders repopulate location data through subsequent pings; the database reconciler re-enqueues eligible READY orders |
| offer ignored for 30 s | offer becomes EXPIRED | sweeper re-queues for the next rider |
| duplicate queue entries | second dispatch sees a live offer and waits | none needed; dispatch is idempotent |
| no rider nearby | order stays READY | retried every 3 s |
| webhook replayed | `duplicate`, no second effect | none needed |
| webhook retried after a crash | processed once | atomic event claim and order update |
| SSE client disconnects | emitter removed | client reconnects and gets a snapshot |

The queue is only a hint about where to look. PostgreSQL is the truth, and the reconciler finds any READY order without a rider and a live offer.

## Live tracking

- A rider ping is one pipelined Redis call (`GEOADD` + `ZADD`), then a `RiderLocationUpdatedEvent` published to Redis pub/sub.
- Status changes publish only the order id, after commit. The hub reloads the order, so streams always show committed state.
- `TrackingHub` keeps the open SSE connections of its own instance. Events are processed on four single-thread executors chosen by hash of the order id, which keeps per-order ordering and stops a slow client blocking others.
- Every event contains the full state, so a missed pub/sub message does not matter. A new connection starts with a `snapshot`, and a keepalive comment arrives every 15 seconds.
- Every instance subscribes to the same channels, so more instances need no code change.
- ETA is haversine distance times 1.3 at 20 km/h (plus a 2-minute handover before pickup), and `null` with an explanatory `eta_stage` when data is missing.

## Payments

The webhook body is read as raw bytes and verified before parsing: HMAC-SHA256 over `"<t>.<raw body>"`, compared in constant time, then a 300-second timestamp check. Processing is one transaction: lock the order, check the amount, `INSERT ... ON CONFLICT DO NOTHING` into `payment_events`, then mark the order paid and move it to `ACCEPTED`. A duplicate returns 200 because real providers retry on non-2xx responses.

## AI support

```mermaid
flowchart LR
  Q[Question] --> A[Resolve order and check access in Java]
  A --> L[LLM with 4 read-only tools]
  L -->|tool calls| T[Tools read PostgreSQL and Redis facts]
  T --> L
  L --> G{Grounding check}
  G -->|called a tool and consistent with real status| R1[Answer, structured fields from DB]
  G -->|no tool or contradicts status| R2[Rules answer from the same facts]
  A -.->|no API key or LLM error| R2
```

- Tools: `get_order_status`, `get_rider_location`, `get_delay_analysis`, `list_my_orders`.
- `status`, `eta_seconds`, `late` and `delay_category` come from loaded facts, never from model text.
- User-typed item names are not given to the model. The system prompt treats tool results as data, not instructions.
- Delay classification is deterministic: five stages (payment, preparation, rider search, pickup, transit), each with a configurable limit; the stage that overshot most is the reason.

## Deployment

```mermaid
flowchart LR
  G[GitHub repository] -->|Docker build| RS[Render web service]
  RS --> DB[(Render PostgreSQL)]
  RS --> KV[(Render Key Value, Redis-compatible)]
  U[Customers, riders, graders] -->|HTTPS| RS
```

One Docker image. Configuration comes from environment variables, with no secrets in the repository. JVM memory settings are explicitly bounded for small containers. Load testing showed that the constrained Render Free instance could handle smaller workloads but struggled with the 100-rider polling workload. Deployment capacity and Redis connection limits remain operational constraints.

## Trade-offs

| Decision | Why | Cost |
|---|---|---|
| PostgreSQL row locks and conditional updates, not distributed locks | strongest guarantee, data already lives there | contention on hot rows; fine at this scale |
| Redis for locations and queue | pings are write-heavy and disposable | Redis loss delays dispatch until repaired |
| Redis list queue plus a DB reconciler | simple, fast and self-healing | at-least-once; dispatch must be idempotent |
| Soft capacity reservation at offer time | avoids locking many rider rows during accept | a rider can briefly hold a doomed offer and gets 409 |
| SSE instead of WebSocket | one-way data, plain HTTP, automatic reconnect | no client-to-server channel |
| Pub/sub for tracking fan-out | works across instances | fire-and-forget, so a snapshot repairs gaps |
| Straight-line ETA | no routing dependency | rough, ignores roads and traffic |
| Payment auto-accepts the order | the brief says accept only after payment | restaurant cannot reject a paid order from PLACED |
| LLM only phrases text; facts come from Java | prevents invented statuses | plainer text when the model is untrusted |
| Rule-based delay classes | consistent, testable categories for ops | thresholds are configuration, not learned |
| Riders poll for offers | matches the required GET offers hook | extra CPU and up to one second of delay |

## Testing

- Unit tests for the state machine and webhook signature verification.
- Integration tests on real PostgreSQL and Redis (Testcontainers), with dispatch workers disabled so tests create the races themselves: parallel dispatch of one order, competing accepts for one slot, repeated accepts, late accept, parallel dispatch to one rider, and a multi-rider stress test with database invariant checks.
- Idempotency and webhook-replay tests under parallel requests.
- `simulator/simulate.mjs` runs the grader's workload and checks invariants against the final server state.

## Known limits and next steps

- Rate limiting (Redis counters in a filter, 429 with `Retry-After`).
- Order batching (bundle offers: lock both orders in id order, take two slots in one conditional update).
- Surge-aware assignment (demand per area, priority queue as a Redis sorted set).
- Radius expansion based on how long an order has waited.
- Push offers to riders instead of polling.
- Job locks for scheduled tasks when running several instances.
- Metrics, tracing and alerts; token revocation; idempotency key expiry.