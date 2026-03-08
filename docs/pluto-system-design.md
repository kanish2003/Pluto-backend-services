# Pluto – Backend Systems & Algorithm Design

Focus: **delivery** — Pluto owns and operates the delivery system end to end. We are not focusing on optimization of
goods or store locations; the API provides **client, pickup, and drop**, and we handle the rest.

## 1. High-level flow

1. **API request** arrives with **client**, **pickup**, and **drop**.
2. **Order creation** – create an Order with client, pickup, drop (rider and route filled later).
3. **Rider allocation** – allocate an available rider (and vehicle) to the order.
4. **Route** – compute route (pickup → drop); assign to rider.
5. **Execution** – rider goes to pickup, then to drop; tracking until delivered.

Optimizations (telemetry, reallocation, etc.) build on top.

---

## 2. Order fulfillment flow

```
API: client, pickup, drop
        ↓
Order Service creates order (client_id, pickup_id, drop_location_id)  [status: CREATED]
        ↓
Rider Allocation Service finds available rider                        [status: ASSIGNED]
        ↓
Rider notified (push notification)
        ↓
Trip start — rider heads to pickup                                    [status: RIDER_EN_ROUTE_PICKUP]
        ↓
Rider arrives at pickup                                               [status: PICKED_UP]
        ↓
Out for delivery — rider heads to drop                                [status: OUT_FOR_DELIVERY]
        ↓
Order delivered                                                       [status: DELIVERED]
        ↓
Hub Allocation Service assigns nearest hub with capacity
        ↓
Rider marked AVAILABLE, heads to hub (can get new orders mid-route)
```

---

## 3. Major components (current view)

| Component                           | Responsibility                                                                          |
|-------------------------------------|-----------------------------------------------------------------------------------------|
| **API Gateway / Request Ingestion** | Receives delivery request (client, pickup, drop), validates, forwards to Order Service. |
| **Order Service**                   | Creates order with client, pickup, drop.                                                |
| **Route Optimization Service**      | Computes route (direct or optimized), attaches to Order.                                |
| **Order / Trip Management**         | Order entity lifecycle, status updates, pickup/drop/return.                             |
| **Fleet & Hub Data**                | Hubs, vehicles, riders – state and availability.                                        |
| **Maps / Routing Provider**         | Currently uses Google Maps API for ETA and exact distance. In future, we can build an in-house routing engine using OpenStreetMap data to reduce cost and latency at scale. The service is behind a `RoutingService` interface so swapping providers requires no changes to allocation logic. |

We **first finalize entities**, then define services and their APIs.

---

## 4. Services (to be detailed after entities)

- **Order Service** – creates order from API input (client, pickup, drop); also handles trip lifecycle transitions (trip
  start, arrived at pickup, picked up, out for delivery, delivered, cancel).
- **Rider Allocation Service** – finds available rider and assigns order; two modes: **time-optimised** (quick commerce)
  or **distance-optimised** (cost efficiency, e.g. normal food delivery).
- **Hub Allocation Service** – after delivery, assigns the rider to the nearest hub with available capacity; rider is
  marked `AVAILABLE` so they can receive new orders while returning.
- **Route Optimization Service** – computes route; order assigned to rider.
- **Breakdown & Re-allocation Service** – handles vehicle breakdowns mid-delivery; checks whether the parcel has been
  picked up yet and re-allocates accordingly (original pickup or stranded rider's location).
- **Tracking Service** – updates delivery progress until order delivered.

Other services (e.g. Telemetry, Reliability, Analytics) can be added when we discuss optimizations.

---

### 4.1 Order Service

**Endpoint**

`POST /api/orders`

**Input** (JSON request body)

- `client_id` (long)
- `pickup_id` (long) — PickupPoint (store / warehouse / dark store)
- `drop_location_id` (long) — Location for delivery

**Behaviour**

1. Create a row in the Order table with:
    - `id` (generated)
    - `client_id`
    - `pickup_id`
    - `drop_location_id`
    - `status` → `CREATED`
    - `created_at` → current time
2. Push `{order_id, priority}` to the appropriate SQS queue:
    - If priority = `EXPRESS` → push to **Express Queue**
    - If priority = `STANDARD` → push to **Standard Queue**
3. Return the created order to the client (sync response — client does not wait for rider allocation).

- Other Order fields (`rider_id`, `pickup_time`, `delivery_time`) are left unset for later services (Rider Allocation,
  Tracking).

**Output**

- Returns the full Order DTO: `id`, `rider_id`, `client_id`, `pickup_id`, `drop_location_id`, `status`, `created_at`,
  `pickup_time`, `delivery_time`.

**Flow**

```
Client → POST /api/orders {client_id, pickup_id, drop_location_id}
            ↓
      OrderController
            ↓
      OrderService.createOrder():
        1. Build OrderEntity (client_id, pickup_id, drop_location_id, status=CREATED, created_at=now)
        2. Save to DB → get generated id
        3. Push {order_id, priority} to SQS (Express or Standard queue)
        4. Return OrderDTO to controller
            ↓
      Controller returns 201 CREATED with OrderDTO
            ↓
      [async from here — client doesn't wait]
            ↓
      SQS Consumer picks up message → calls Rider Allocation Service
```

---

### Why a queue between Order Service and Rider Allocation?

**Why not call Rider Allocation directly from the API?**

A direct API call (Order Service → Rider Allocation in the same request) seems simpler and parallel — request A, B, C
all hit the API at the same time and are processed concurrently by the web server's thread pool. But this has problems:

| Problem                           | Direct API call                                                                                                                             | Queue-based                                                                                            |
|-----------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------|
| **Client blocked**                | Client waits while rider allocation runs (geospatial search, routing API calls = 50–500ms). Slow response.                                  | Client gets `order_id` back instantly. Allocation happens in background.                               |
| **No rider available**            | API returns error to client. Client must retry manually.                                                                                    | Message stays in queue, retried automatically after visibility timeout. Client never sees the failure. |
| **Demand spike (100 orders/sec)** | 100 concurrent allocation calls hit the DB and routing API at once. DB connections exhausted, routing API rate-limited, cascading failures. | Queue absorbs the burst. Consumers process at a controlled rate. System stays stable.                  |
| **Retry logic**                   | You must build retry inside the API handler (complex, blocks the thread longer).                                                            | Built into the queue (visibility timeout, max retries, DLQ).                                           |
| **Prioritization**                | All requests are equal. No way to say "express before standard."                                                                            | Two queues: Express processed first.                                                                   |
| **Observability**                 | Hard to know how many orders are waiting for riders.                                                                                        | Queue depth = exact count of pending orders. Feeds into Hub Allocation demand pressure.                |
| **Rate control**                  | No control — if 1000 requests come in, 1000 allocation calls fire.                                                                          | Consumer count controls throughput. Add consumers to scale, reduce to protect downstream.              |

**Summary:** The queue gives you **async processing, automatic retry, demand absorption, prioritization, and rate
control** — none of which you get from a direct API call.

---

### Queue architecture

**Two queues** — one per order type (different urgency, different processing priority):

| Queue              | Orders                             | Why separate                                          |
|--------------------|------------------------------------|-------------------------------------------------------|
| **Express Queue**  | Quick commerce (tight SLA)         | Processed first, more consumers, shorter retry window |
| **Standard Queue** | Normal food delivery (relaxed SLA) | Can wait longer, fewer consumers                      |

**Dead Letter Queue (DLQ)** — orders that fail allocation after max retries. Sent here for ops/manual intervention.

**Async flow:**

```
Client → POST /orders (sync, fast)
            ↓
      Order Service:
        1. Create order in DB (status: CREATED)
        2. Push {order_id, priority} to queue (Express or Standard)
        3. Return {order_id, status: CREATED} to client
            ↓
      [async from here — client doesn't wait]
            ↓
      Consumer (long polling — picks up message within milliseconds):
        1. Pick message from queue
        2. Call Rider Allocation Service(order_id)
        3. Success → ACK message (removed from queue)
        4. Failure (no rider) → NACK → message retries after visibility timeout
```

**Queue timings:**

| Setting                          | Express                 | Standard                |
|----------------------------------|-------------------------|-------------------------|
| Polling                          | Long poll (~0ms pickup) | Long poll (~0ms pickup) |
| Visibility timeout (retry delay) | 15–20 seconds           | 30–60 seconds           |
| Max retries                      | 3–4                     | 5–10                    |
| TTL (max time in queue)          | ~2 minutes              | ~10 minutes             |
| After TTL                        | → DLQ                   | → DLQ                   |

**Consumers:**

- A consumer is a worker process that reads from the queue and calls Rider Allocation.
- **Inside one consumer: sync** — pick message → process → ACK → pick next. One at a time.
- **Across multiple consumers: parallel** — each consumer processes independently. More consumers = more parallel
  processing.
- Express queue: 3–5 consumers. Standard queue: 2–3 consumers.
- At scale: auto-scale consumer count based on queue depth (e.g. Kubernetes HPA, or AWS Lambda triggered by SQS).
- If single queue becomes a bottleneck: partition by zone (e.g. Kafka partitions). Each partition consumed
  independently.

---

### 4.2 Rider Allocation Service

**Allocation is dynamic and greedy** — not static or pre-scheduled. It is greedy because each order is allocated
independently: pick the single best rider right now for this order, without considering future orders or global
optimality across all orders.

- We search **all AVAILABLE riders**, not just ones sitting at a hub. A rider who just delivered and is heading back to
  a hub (status `AVAILABLE`) is in the candidate pool. Their **live location** (from telemetry) is used for
  distance/ETA, not their hub's location.
- Allocation happens **per order, in real time**. Every new order triggers a fresh search: "who is available right now,
  where are they, who can get there fastest?"
- The **candidate pool changes constantly**: riders finish deliveries and enter the pool, riders get assigned and leave
  the pool, locations update via telemetry, battery/range changes with every km.
- Riders can be **intercepted mid-route to hub**. Hub Allocation marks the rider `AVAILABLE` while driving to the hub.
  If a new order comes in and they're the best match, they get reassigned — no need to reach the hub first.

| Static allocation                                                           | Dynamic allocation (ours)                                              |
|-----------------------------------------------------------------------------|------------------------------------------------------------------------|
| Assign riders to hubs at shift start; they only serve orders from that hub. | Any AVAILABLE rider anywhere can serve any order.                      |
| Candidate pool fixed for a time window.                                     | Candidate pool changes in real time (location, availability, battery). |
| Simple, predictable.                                                        | More complex, but better utilisation and faster delivery.              |

**Input**

- `order_id` (from Order Service)

**Output**

- Updated Order (with `rider_id` set, status `ASSIGNED`).

**Side effects (internal, not returned)**

- Vehicle status → `BUSY`.
- Rider status → `ON_DELIVERY`.
- Push notification to rider (includes pickup and drop location to start the journey).

Rider allocation has two modes:

| Type                   | Objective                                 | Use case                                  |
|------------------------|-------------------------------------------|-------------------------------------------|
| **Time-optimised**     | Minimise total ETA (fastest delivery)     | Quick commerce                            |
| **Distance-optimised** | Minimise total distance (cost efficiency) | Normal food delivery, standard deliveries |

---

#### 4.2.1 Time-optimised rider allocation

**Input**

- `order_id` (from Order Service)

**Service flow**

1. Receive `order_id` from the Order Service.
2. Fetch the Order from the database.
3. Retrieve the pickup location from the PickupPoint (order → `pickup_id` → PickupPoint → `location_id` → Location).
4. Retrieve the drop location from the Location table (order → `drop_location_id` → Location).
5. Fetch all available riders/vehicles within a predefined search radius of the pickup location.
6. For each candidate vehicle, compute **ETA(vehicle → pickup)** using a routing service (e.g. Google Maps / internal
   routing engine).
7. Compute **ETA(pickup → drop)** for the order.
8. Calculate **total ETA = ETA(vehicle → pickup) + ETA(pickup → drop)**.
9. Select the vehicle with the **minimum total ETA**.
10. Fetch the rider associated with the selected vehicle.
11. Update the Order with `rider_id` and set status → `ASSIGNED`.
12. Update the **Vehicle** status → `BUSY`.
13. Update the **Rider** status → `ON_DELIVERY`.
14. Persist all updates in the database.
15. Return the updated Order.

---

#### 4.2.2 Distance-optimised rider allocation (Distance / Cost Optimized)

**Input**

- `order_id` (from Order Service)

**Service flow**

1. Receive `order_id` from the Order Service.
2. Fetch the Order from the database.
3. Retrieve the pickup location from the PickupPoint (order → `pickup_id` → PickupPoint → `location_id` → Location).
4. Retrieve the drop location from the Location table (order → `drop_location_id` → Location).
5. Fetch all available riders/vehicles within a predefined search radius of the pickup location.
6. For each candidate vehicle, compute **distance(vehicle → pickup)** (e.g. via routing service or Haversine).
7. Select the vehicle with the **minimum pickup distance**.
8. Fetch the rider associated with the selected vehicle.
9. Assign the rider to the order (`order.rider_id`).
10. Update the Order status → `ASSIGNED`.
11. Update the Vehicle status → `BUSY`.
12. Update the Rider status → `ON_DELIVERY`.
13. Persist all updates in the database.
14. Return the updated Order.

---

### 4.3 Post-Delivery Routing Service (Hub + Charging Allocation)

**Why not fixed hub assignment?**

In most systems, vehicles are permanently assigned to a hub — after every delivery, the rider goes back to the same
hub. That's simple but rigid. If Hub A has no orders and Hub C is drowning in demand, vehicles sitting idle at Hub A
can't help. In our system, vehicles are not fixed to a hub. After every delivery, the system dynamically decides
where the rider should go — a hub or a charging station — based on battery level, demand, and distance.

**Trigger**

- Order status → `DELIVERED` (delivery complete, rider and vehicle freed).

**Input**

- `rider_id`
- Rider's current location (drop location or live telemetry position)
- Vehicle battery level (SoC from telemetry)

**Candidate pool**

The service evaluates **both hubs and charging stations** in a single candidate pool:

- **Hubs** — scored using distance and demand pressure.
- **Charging stations** — scored using distance only (demand = 0) plus a small penalty (`CHARGING_PENALTY = 0.1`) to
  ensure hubs are always preferred when battery is healthy.

Charging stations only enter the candidate pool when battery is below 30%.

**Adaptive weights**

W1 (distance) and W2 (demand) are not fixed — they shift based on battery level:

| Battery % | W1 (distance) | W2 (demand) | Behaviour |
|-----------|---------------|-------------|-----------|
| 80%+      | 0.2           | 0.8         | Go where demand is, distance barely matters |
| 50–80%    | 0.4           | 0.6         | Balanced |
| 30–50%    | 0.6           | 0.4         | Prefer closer locations |
| 20–30%    | 0.8           | 0.2         | Strongly prefer nearest option |
| <20%      | 0.98          | 0.02        | Critically low — get to closest viable option ASAP |

**Scoring function**

```
weighted_demand  = (express_pending × 3.0) + (standard_pending × 1.0)
demand_pressure  = weighted_demand / (available_riders + 1)

score(hub)              = W1(battery) × (distance / 50) - W2(battery) × (demand_pressure / 30)
score(charging_station) = W1(battery) × (distance / 50) + CHARGING_PENALTY
```

Lower score wins. As battery drops, W1 grows and distance dominates — nearby charging stations can beat farther hubs.
As battery is healthy, W2 grows and demand dominates — hubs with orders always win.

**Service flow**

1. Get rider's current location and vehicle battery level.
2. Build candidate pool:
    - Always include hubs where `current_vehicles < capacity`.
    - If battery ≤ 30%, also include charging stations with `available_slots > 0`.
3. Compute adaptive W1 and W2 based on battery percentage.
4. Score each candidate.
5. Pick the candidate with the **lowest score**.
6. If winner is a **hub**:
    - Update `vehicle.hubId` to the selected hub.
    - Set Rider status → `AVAILABLE` (can be intercepted for new orders mid-route).
    - Set Vehicle status → `AVAILABLE`.
7. If winner is a **charging station**:
    - Set Rider status → `CHARGING` (not available for new orders).
    - Rider goes to charge until full.
    - After charging completes → re-run hub allocation (battery is now full, demand dominates, hub always wins).

**Edge cases**

- **All hubs full** — assign nearest hub anyway (soft capacity limit).
- **No pending orders anywhere** — demand pressure is 0 for all hubs. Charging penalty ensures hubs still beat
  charging stations when battery is healthy.
- **One hub has massive express spike** — high demand pressure dominates, that hub wins regardless of distance.
- **No charging loop** — after charging, battery is full → W2 dominates → hubs always win → rider goes to hub, not
  another charging station.

---

### 4.4 Breakdown & Re-allocation Service

**Trigger**

- Rider or system reports a vehicle breakdown during an active delivery.

**Input**

- `order_id` (the affected order)
- `rider_id` (the stranded rider)

**Behaviour**

The service checks the order status to decide how to re-allocate:

**Case 1: Breakdown BEFORE pickup** (status = `ASSIGNED` or `RIDER_EN_ROUTE_PICKUP`)

The parcel is still at the pickup point — nobody has collected it. Re-allocation is straightforward.

1. Set old Vehicle status → `MAINTENANCE`.
2. Set old Rider status → `OFFLINE`.
3. Clear `rider_id` on the order, set status back to `CREATED`.
4. Re-run rider allocation — new rider goes to the **original pickup point**, picks up the parcel, delivers normally.

**Case 2: Breakdown AFTER pickup** (status = `PICKED_UP` or `OUT_FOR_DELIVERY`)

The parcel is physically with the stranded rider — it's no longer at the pickup point. A new rider can't go to the
original pickup location because there's nothing to collect.

1. Set old Vehicle status → `MAINTENANCE`.
2. Set old Rider status → `OFFLINE`.
3. Save the stranded rider's **current location** — this becomes the effective pickup for the new rider.
4. Re-run rider allocation using the **stranded rider's location** as the pickup (not the original pickup point).
   The drop location stays the same.
5. New rider goes to stranded rider → collects parcel → continues to original drop.

**Why collect from the stranded rider instead of re-picking from the pickup point?**

- The parcel has already been picked up — the pickup point may not have another one ready.
- The stranded rider is likely somewhere between the pickup and drop, so the new rider's trip is shorter.
- One trip instead of two (no separate return logistics for the old parcel).
- Customer gets their order faster.

**Flow**

```
Breakdown reported (API: order_id, rider_id)
        ↓
Old vehicle → MAINTENANCE, old rider → OFFLINE
        ↓
Check order status:
        ↓
  BEFORE pickup (ASSIGNED / EN_ROUTE)?
    → Clear rider_id, status → CREATED
    → Re-allocate using original pickup point
        ↓
  AFTER pickup (PICKED_UP / OUT_FOR_DELIVERY)?
    → Use stranded rider's current_location_id as new pickup
    → Re-allocate using stranded location → same drop
        ↓
New rider assigned, delivery continues
```

**Order status during re-allocation:** The order moves backwards in the lifecycle — back to `CREATED` (before pickup)
or back to `ASSIGNED` (after pickup, once new rider is found). No new status is needed. Internal state is tracked on
the Rider and Vehicle entities, not the order. The order status reflects what the customer sees, not internal logistics.

---

## 5. Data ownership per service

| Service                          | Owns (read/write)                                                                  | Reads from (read-only)                |
|----------------------------------|------------------------------------------------------------------------------------|---------------------------------------|
| **Order Service**                | Order                                                                              | Client, PickupPoint, Location         |
| **Rider Allocation Service**     | Order (updates rider_id, status), Rider (updates status), Vehicle (updates status) | PickupPoint, Location, Hub            |
| **Hub Allocation Service**       | Rider (updates hub_id, status), Vehicle (updates status)                           | Hub, Order (counts pending), Location |
| **Breakdown & Re-allocation**    | Order (clears rider_id, resets status), Rider (status → OFFLINE), Vehicle (status → MAINTENANCE) | Rider (current location), Order (status check) |
| **Tracking Service**             | Order (updates status, timestamps)                                                 | Rider, Location                       |
| **Fleet / Hub Data**             | Hub, Vehicle, Rider                                                                | Location                              |
| **Client Service**               | Client, ClientAddress                                                              | Location                              |

Each service is the **single owner** of the entities it writes to. Other services read that data but do not write to it
directly.

---

## 6. Entities

All core entities and their attributes are defined in **[ENTITIES.md](./ENTITIES.md)**.  
Core algorithm deep dive is in **[Part 3 — Algorithms](./part3-algorithms-deep-dive.md)**.
