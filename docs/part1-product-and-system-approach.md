# Part 1: Product & System Approach

## Approach

The approach was to keep the product simple but optimised — build the core delivery flow end-to-end first (order
creation, rider allocation, delivery, hub return), get it working correctly, and then design each piece so it can scale
independently. Every service is built with expansion in mind: new hubs can be added without changing allocation logic,
rider supply distributes automatically based on real-time demand, and the queue-based architecture absorbs order spikes
without overwhelming downstream services. The goal was not to over-engineer upfront, but to make sure the foundations
(entity design, service boundaries, algorithm structure) support growth without requiring a rewrite.

---

## How the system is broken into major components

I split the system into a few high-level pieces based on what each one needs to own:

- **API layer** — this is the entry point. It takes in a delivery request (client, pickup location, drop location),
  validates it, and hands it off to the Order Service. Nothing fancy here, just a clean REST interface.

- **Order Service** — owns the order entity and its lifecycle. It creates the order, tracks it through every status
  change (created, assigned, picked up, out for delivery, delivered), and sets timestamps along the way. This is the
  backbone — everything else hangs off it.

- **Rider Allocation Service** — the core algorithm. Given an order, it finds the best available rider. I built two
  strategies here: one optimised for speed (for quick commerce / express orders) and one optimised for distance (for
  standard deliveries where cost matters more). A factory picks the right one based on order priority.

- **Post-Delivery Routing Service** — kicks in after a delivery is done. Instead of just sending the rider to the
  nearest hub, it scores hubs and charging stations in the same pool using adaptive weights driven by battery level.
  When battery is healthy, demand dominates (rider goes where orders are). When battery is low, distance dominates
  (rider goes to the closest hub or charger). Riders end up where they're actually needed.

- **Breakdown & Re-allocation Service** — handles vehicle breakdowns mid-delivery. It checks whether the parcel was
  already picked up: if not, re-allocates from the original pickup point; if yes, the new rider collects the parcel
  from the stranded rider's current location and continues to the drop.

- **Fleet & Hub Data** — the state layer. Hubs, vehicles, riders — their availability, location, battery levels,
  capacity. Every other service reads from this to make decisions.

- **Routing / Maps Provider** — external dependency for computing actual ETAs and distances between two points. In the
  current implementation I'm using Haversine as an approximation, but this can be swapped for Google Maps or any routing
  engine.

---

## Key backend services

### 1. Order Service

Takes in `client_id`, `pickup_id`, and `drop_location_id` from the API and creates an order. The order then moves
through a lifecycle:

```
CREATED → ASSIGNED → RIDER_EN_ROUTE_PICKUP → PICKED_UP → OUT_FOR_DELIVERY → DELIVERED
```

I set `pickupTime` when the rider picks up the order and `deliveryTime` when it's delivered. When the status hits
`DELIVERED`, the service automatically triggers hub allocation for the rider — so it's one seamless flow, no manual
step needed.

### 2. Rider Allocation Service

This is where the interesting logic lives. It's a dynamic, greedy, per-order allocation — every new order triggers a
fresh search across all available riders. The candidate pool isn't fixed; it changes in real time as riders finish
deliveries, get assigned, or update their location.

I built two modes:

- **Time-optimised** (for EXPRESS) — computes total ETA (rider to pickup + pickup to drop) for each candidate and picks
  the fastest. This is for quick commerce where delivery speed is everything.
- **Distance-optimised** (for STANDARD) — picks the rider closest to the pickup point. Simpler, cheaper, good enough
  for normal food delivery.

Both modes filter candidates by a 10 km search radius and check that the vehicle has enough range to complete the trip.
A `RiderServiceFactory` decides which strategy to use based on the order's priority.

One important design choice: riders heading back to a hub are still marked `AVAILABLE`. So they can get intercepted
mid-route if a new order comes in and they're the best match. They don't have to reach the hub first.

### 3. Post-Delivery Routing Service (Hub + Charging Allocation)

After a delivery, the system needs to decide where to send the rider next — a hub or a charging station. A naive
"nearest hub" approach leads to some hubs being overstaffed while others are starving with orders piling up. And if
the rider's battery is low, forcing them to a distant hub is risky.

So I built a scoring function that evaluates hubs and charging stations in the same candidate pool, with adaptive
weights driven by the vehicle's battery level:

```
score(hub)     = W1 × (distance / 50) - W2 × (demand_pressure / 30)
score(charger) = W1 × (distance / 50) + CHARGING_PENALTY
```

W1 (distance weight) and W2 (demand weight) shift based on battery: when battery is healthy (80%+), W2=0.8 so
demand dominates — the rider goes where orders are waiting. When battery is critical (<20%), W1=0.98 so distance
dominates — the rider goes to the closest option. Charging stations only enter the pool below 30% battery, and a
small penalty (0.1) ensures they never beat hubs when the rider doesn't actually need to charge.

Edge cases: all hubs full → assign nearest hub anyway (soft limit). After charging to full → demand dominates again,
hub always wins — no charging loop possible.

### 4. Breakdown & Re-allocation Service

If a vehicle breaks down mid-delivery, the system needs to handle it differently depending on whether the parcel has
been picked up yet:

- **Before pickup** — parcel is still at the pickup point. Simple: mark the old rider/vehicle as offline/maintenance,
  reset the order to `CREATED`, and re-run allocation. New rider goes to the original pickup, business as usual.
- **After pickup** — parcel is with the stranded rider. The new rider can't go to the pickup point because there's
  nothing there. Instead, re-allocation uses the stranded rider's current location as the pickup. New rider goes to
  the stranded rider, collects the parcel, and continues to the original drop.

The key decision here was to collect from the stranded rider rather than re-pick from the source. The parcel already
exists and is ready, the stranded rider is closer to the drop than the pickup point, and it avoids needing a separate
return trip.

---

## How services interact

The full flow looks like this:

```
Client → POST /api/orders → Order Service creates order (status: CREATED)
                                    ↓
         POST /api/rider-allocation/{orderId}
                                    ↓
                  RiderServiceFactory picks strategy based on priority
                      EXPRESS  → QuickCommerceRiderServiceImpl (min ETA)
                      STANDARD → StandardRiderServiceImpl (min distance)
                                    ↓
                  Order gets rider_id, status → ASSIGNED
                  Rider → ON_DELIVERY, Vehicle → IN_USE
                                    ↓
         PATCH /api/orders/{id}/status (lifecycle transitions)
                                    ↓
                  On DELIVERED → Post-Delivery Routing auto-triggers
                                    ↓
                  Scores hubs + chargers (adaptive weights from battery)
                  Hub wins → Rider → AVAILABLE, Vehicle → AVAILABLE
                  Charger wins → Rider → CHARGING (re-runs after charge)
```

Each service owns specific data and doesn't step on the others:

- **Order Service** writes to the Order table; reads Client, PickupPoint, Location.
- **Rider Allocation** updates Order (sets rider_id, status), Rider (status), and Vehicle (status); reads PickupPoint
  and Location for distance/ETA calculations.
- **Post-Delivery Routing** updates Rider (hub assignment, status) and Vehicle (status); reads Hub, Charging Station,
  Vehicle (battery), and Order (pending counts) to compute adaptive scoring.
- **Breakdown & Re-allocation** resets Order (clears rider_id, resets status), sets Rider → OFFLINE and Vehicle →
  MAINTENANCE; then re-triggers rider allocation.

---

## System architecture diagram

```
┌──────────────────────────────────────────────────────────────────────────┐
│                              CLIENT APP                                  │
└───────────────────────────────┬──────────────────────────────────────────┘
                                │
                          POST /api/orders
                                │
                                ▼
┌──────────────────────────────────────────────────────────────────────────┐
│                           API GATEWAY                                    │
│                   (validation, routing)                                  │
└───────────────────────────────┬──────────────────────────────────────────┘
                                │
              ┌─────────────────┼─────────────────┐
              ▼                 ▼                 ▼
     ┌─────────────────┐ ┌──────────────┐ ┌────────────────┐
     │  Order Service  │ │   Rider      │ │ Post-Delivery  │
     │                 │ │  Allocation  │ │  Routing       │
     │ • create order  │ │  Service     │ │  Service       │
     │ • lifecycle     │ │              │ │                │
     │   transitions   │ │ • time-opt   │ │ • score hubs + │
     │ • triggers      │ │ • dist-opt   │ │   chargers     │
     │   routing on    │ │ • factory    │ │ • adaptive wts │
     │   DELIVERED     │ │   routing    │ │ • battery-aware│
     └───────┬─────────┘ └──────┬───────┘ └───────┬────────┘
             │                  │                  │
             ▼                  ▼                  ▼
     ┌─────────────────────────────────────────────────────┐
     │                   PostgreSQL                        │
     │                                                     │
     │  orders │ riders │ vehicles │ hubs │ locations │ ...│
     └─────────────────────────────────────────────────────┘
```

## Order lifecycle diagram

```
  ┌─────────┐    allocate    ┌──────────┐   rider heads    ┌───────────────────┐
  │ CREATED ├───────────────►│ ASSIGNED ├────to pickup────►│ RIDER_EN_ROUTE_   │
  └────┬────┘    rider       └──────────┘                  │    PICKUP         │
       │                                                   └────────┬──────────┘
       │                                                            │
  ┌────▼─────┐                                              ┌───────▼────────┐
  │CANCELLED │                                              │   PICKED_UP    │
  └──────────┘                                              │ (pickupTime    │
                                                            │  recorded)     │
                                                            └───────┬────────┘
                                                                    │
                              ┌────────────┐               ┌────────▼─────────┐
                              │ DELIVERED  │◄──────────────│ OUT_FOR_DELIVERY │
                              │(deliveryTime               └──────────────────┘
                              │ recorded)  │
                              └─────┬──────┘
                                    │
                                    ▼
                           Post-Delivery Routing
                           auto-triggers
                           Hub → Rider AVAILABLE
                           Charger → Rider CHARGING
```

## Data ownership per service

Each service is the single writer for the entities it owns. Other services can read that data, but never write to it
directly. This avoids conflicts and keeps responsibilities clear.

```
┌──────────────────────────┐     ┌─────────────────────────┐
│     Order Service        │     │  Rider Allocation       │
│                          │     │  Service                │
│  WRITES:                 │     │  WRITES:                │
│   • Order                │     │   • Order (rider_id,    │
│                          │     │     status)             │
│  READS:                  │     │   • Rider (status)      │
│   • Client               │     │   • Vehicle (status)    │
│   • PickupPoint          │     │                         │
│   • Location             │     │  READS:                 │
│                          │     │   • PickupPoint         │
│                          │     │   • Location            │
└──────────────────────────┘     │   • Hub                 │
                                 └─────────────────────────┘

┌──────────────────────────┐     ┌─────────────────────────┐
│  Post-Delivery Routing   │     │  Breakdown &            │
│   Service                │     │  Re-allocation          │
│                          │     │                         │
│  WRITES:                 │     │  WRITES:                │
│   • Rider (hub_id,       │     │   • Order (clears       │
│     status)              │     │     rider_id, resets    │
│   • Vehicle (hub_id,     │     │     status)             │
│     status)              │     │   • Rider (→ OFFLINE)   │
│                          │     │   • Vehicle             │
│  READS:                  │     │     (→ MAINTENANCE)     │
│   • Hub                  │     │                         │
│   • Charging Station     │     │  READS:                 │
│   • Vehicle (battery)    │     │   • Order (status)      │
│   • Order (pending count)│     │   • Rider (location)    │
│   • Location             │     │                         │
└──────────────────────────┘     └─────────────────────────┘
```

---

## Scale assumptions

I'm designing for a mid-to-large metro deployment:

- **Hubs** — around 50 to 250 in a city, each with capacity for up to ~250 vehicles.
- **Vehicles** — one rider per vehicle; total fleet in the thousands.
- **Orders** — the system needs to handle bursts of 100+ orders per second during peak (lunch rush, dinner rush). The
  queue architecture (Express + Standard SQS queues) is designed to absorb these spikes. Express gets 3–5 consumers,
  Standard gets 2–3.
- **Search radius** — 10 km for finding candidate riders. Wide enough to find someone, narrow enough to keep the
  candidate list manageable.
- **Hub service radius** — 10 km for counting which pending orders are "near" a hub when computing demand pressure.

At higher scale, the queues can be partitioned by zone (e.g. Kafka partitions per city area), and consumer count
scales with queue depth. The allocation algorithms themselves are O(n) in the number of available riders, so they
stay fast even with a large fleet.
