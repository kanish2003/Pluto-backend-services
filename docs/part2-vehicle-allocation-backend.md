# Part 2: Vehicle Allocation Backend System

## 2.1 Design the backend system responsible for allocating vehicles to delivery partners

### Inputs

The allocation system takes in data from five sources:

- **Order** — `order_id`, `pickup_id`, `drop_location_id`, `priority` (EXPRESS or STANDARD). This tells us where the
  parcel needs to go and how urgently.
- **Riders** — each rider has an `id`, `current_location_id`, `vehicle_id`, and `status` (AVAILABLE, ON_DELIVERY,
  OFFLINE, etc.). We only consider riders with status `AVAILABLE`.
- **Vehicles** — each vehicle has a `type`, `plate_number`, `hub_id`, `battery`, `range_km`, and `status`. We check
  that the vehicle is `AVAILABLE` and has enough range to complete the full trip (rider → pickup → drop).
- **Hubs** — each hub has a `location_id`, `capacity`, and `current_vehicles`. Used for post-delivery hub assignment
  and for understanding rider distribution across the city.
- **Pickup Points** (stores / warehouses / dark stores) — each has a `location_id`, `name`, and `type`. The pickup
  location is resolved through the pickup point to get lat/lng for distance calculations.

### Outputs

- **Updated Order** — `rider_id` set, status changed to `ASSIGNED`.
- **Updated Rider** — status changed to `ON_DELIVERY`.
- **Updated Vehicle** — status changed to `IN_USE`.

The client gets back the order with the assigned rider. From here, the rider heads to the pickup point and the delivery
lifecycle begins.

### Core constraints

The system enforces these constraints before selecting a rider:

- **Availability** — only riders with status `AVAILABLE` and vehicles with status `AVAILABLE` are considered. Riders
  who are offline, on break, or already delivering are excluded.
- **Search radius** — candidates must be within 10 km of the pickup point (Haversine distance). This keeps the
  candidate list manageable and avoids assigning a rider who's too far away.
- **Battery / Range** — the vehicle's `range_km` must be enough to cover the full trip: rider → pickup + pickup → drop,
  plus a buffer. If the vehicle can't make it, it's filtered out before scoring.
- **Demand / Priority** — EXPRESS orders use time-optimised allocation (fastest delivery), STANDARD orders use
  distance-optimised allocation (cheapest delivery). A `RiderServiceFactory` picks the right strategy based on order
  priority.
- **SLAs** — EXPRESS orders go through a separate queue with shorter retry windows (15–20s visibility timeout, 2 min
  TTL) and more consumers (3–5). STANDARD orders get longer windows (30–60s timeout, 10 min TTL) and fewer consumers
  (2–3).

### When does allocation happen?

Allocation is triggered **per order, in real time**. Every time an order is created, the system searches for the best
available rider at that moment. There's no batch processing or scheduled assignment — each order gets its own allocation
run.

In the designed architecture, Order Service pushes `{order_id, priority}` to an SQS queue (Express or Standard) after
creating the order. A consumer picks up the message and calls Rider Allocation. The client doesn't wait — they get
`order_id` back immediately.

### Is allocation static or dynamic?

**Dynamic.** The candidate pool changes constantly:

- Riders finish deliveries and become available.
- Riders get assigned and leave the pool.
- Rider locations update via telemetry.
- Vehicle battery/range changes with every km driven.

Every allocation is a fresh search: "who is available right now, where are they, who can get there fastest (or cheapest)?"

This is different from static allocation where riders are assigned to hubs at shift start and only serve orders from
that hub. In our system, any `AVAILABLE` rider anywhere can serve any order. A rider heading back to a hub after a
delivery is still in the candidate pool — they can be intercepted mid-route if a new order comes in and they're the
best match.

### How do you handle real-time changes?

**Delays** — with real-time telemetry, the system can detect if a rider isn't progressing (stuck in traffic, not
moving). If the delay exceeds a threshold, the order can be re-queued for allocation to a different rider.

**Cancellations** — depends on timing:
- Before pickup: set order to `CANCELLED`, release rider back to `AVAILABLE`, vehicle back to `AVAILABLE`. Hub
  allocation triggers to send the freed rider somewhere useful.
- After pickup: the parcel is with the rider. The order is cancelled but requires a return flow — rider takes the
  parcel back to the pickup point or a return hub.

**Breakdowns** — the system checks whether the parcel has been picked up:
- Before pickup: mark vehicle → `MAINTENANCE`, rider → `OFFLINE`, reset order to `CREATED`. Re-allocate normally —
  new rider goes to the original pickup point.
- After pickup: the parcel is with the stranded rider. The new rider is allocated to the **stranded rider's current
  location** (not the original pickup), collects the parcel, and continues to the original drop. This is faster and
  avoids a separate return trip.

The key design choice: because allocation is dynamic and stateless, handling disruptions is just "re-run the same
algorithm with the current state of the world." There's no static schedule to rewrite or fixed assignment to undo.

---

## 2.2 Algorithms and strategies for vehicle allocation

I use three strategies in the system, each for a different part of the delivery lifecycle:

### 1. Greedy allocation (rider allocation — both modes)

This is the core strategy. For each order, we greedily pick the single best rider available right now, without
considering future orders or global optimality.

**How it works:**
1. Fetch all `AVAILABLE` riders within 10 km of the pickup.
2. Filter by vehicle range (must cover full trip + buffer).
3. Score each candidate and pick the best one.

**Two scoring modes:**

- **Time-optimised** (EXPRESS) — compute total ETA for each candidate: `ETA(rider → pickup) + ETA(pickup → drop)`.
  Pick the rider with the lowest total ETA. This minimises delivery time for quick commerce.
- **Distance-optimised** (STANDARD) — compute `distance(rider → pickup)` for each candidate. Pick the rider with the
  shortest pickup distance. This minimises cost for standard deliveries.

**Why greedy?** It's simple, fast (O(n) in the number of available riders), and works well for real-time per-order
allocation where the candidate pool changes constantly. A global optimizer would be better in theory but impractical
for real-time allocation where orders arrive continuously.

**Limitation:** It doesn't consider future orders. If two orders arrive 5 seconds apart, the first one takes the best
rider, and the second one gets whoever's left — even if swapping would have been better globally.

### 2. Cost-function optimization with adaptive weights (post-delivery routing)

After a delivery, the system scores both hubs and charging stations in a single candidate pool using a weighted cost
function. The key twist: the weights aren't fixed — they adapt based on the vehicle's battery level.

```
score(hub)     = W1(battery) × (distance / 50) - W2(battery) × (demand_pressure / 30)
score(charger) = W1(battery) × (distance / 50) + CHARGING_PENALTY (0.1)
```

W1 and W2 shift with battery: at 80%+ battery, W1=0.2 and W2=0.8 (demand-heavy — go where orders are). At <20%
battery, W1=0.98 and W2=0.02 (distance-heavy — get to the closest option). Charging stations only enter the pool
when battery ≤ 30%.

**Why this matters:** A fixed-weight nearest-hub approach leads to overstaffed and understaffed hubs. The adaptive
cost function solves two problems at once: it routes riders to where they're needed (demand-aware), and it ensures
low-battery vehicles reach a charger before they're stranded (battery-aware).

**Why it works:** Edge cases resolve naturally. No pending orders anywhere → demand is 0, hubs win on distance.
Express spike at one hub → demand pressure dominates, riders flock there. After charging to full → W2=0.8, hubs
always beat chargers. The `CHARGING_PENALTY` prevents chargers from winning when battery is fine. No charging loops.

**Limitation:** Greedy per rider — 5 riders finishing simultaneously are scored independently and might all pick the
same hub. A global optimizer (Hungarian / LP) would distribute better but adds complexity for real-time use.

### 3. Priority-based matching (queue architecture)

Orders are separated into two queues by priority:

- **Express Queue** — quick commerce, tight SLAs. Processed first, more consumers (3–5), shorter retry windows.
- **Standard Queue** — normal delivery, relaxed SLAs. Can wait longer, fewer consumers (2–3).

A `RiderServiceFactory` routes each order to the correct allocation strategy based on priority. EXPRESS orders use
time-optimised allocation (speed matters), STANDARD orders use distance-optimised allocation (cost matters).

**Why separate queues?** So that express orders are never stuck behind a backlog of standard orders. During a demand
spike, express orders still get processed quickly because they have their own consumer pool.

### 4. Constraint-based filtering (pre-filter step)

Before scoring, every candidate goes through hard constraint checks:

- Rider status must be `AVAILABLE`
- Vehicle status must be `AVAILABLE`
- Rider must be within 10 km search radius of pickup
- Vehicle range must cover: `rider → pickup + pickup → drop + buffer`

Only candidates that pass all constraints are scored. This keeps the scoring step fast and avoids allocating a vehicle
that can't physically complete the delivery.

### 5. Predictive / demand-aware allocation (future enhancement)

Currently, hub allocation uses real-time demand (pending orders right now). Battery-aware routing is already built
(adaptive weights handle this). The next step would be adding predicted demand based on historical patterns:

- Day-of-week and time-of-day patterns (lunch rush, dinner rush)
- Zone-level demand forecasting
- `effective_demand = current_pending + (forecast_weight × predicted_orders)`

This would allow **pre-positioning** — moving idle riders to high-demand hubs before the rush starts, instead of
reacting after orders pile up. For example: "It's 11:15, lunch rush starts at 11:30 in Zone C. Move idle riders to
Hub C now." The same scoring function works — just replace current demand with predicted demand.

### Why this combination works

Each strategy handles a different problem:

- **Greedy allocation** — fast, real-time, per-order rider assignment
- **Adaptive cost-function** — battery-aware post-delivery routing to hubs or chargers
- **Priority-based matching** — SLA-aware order separation
- **Constraint filtering** — hard limits that can't be violated (range, availability)

Together they cover the full delivery cycle: order comes in → rider allocated (greedy + priority) → delivery happens →
rider routed to best hub or charger (adaptive cost-function) → charges if needed → available for next order.
