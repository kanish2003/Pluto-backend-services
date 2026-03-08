# Part 3: Algorithms — Deep Dive

## 3.1 Post-Delivery Routing with Adaptive Demand-Weighted Scoring

### Why I picked this algorithm for the deep dive

The system has two core allocation algorithms — rider allocation (pre-delivery) and post-delivery routing. Rider
allocation is important but relatively straightforward: find the nearest/fastest available rider, assign them. Most
delivery platforms solve this reasonably well.

Post-delivery routing is where I believe the real differentiation happens. What a rider does *after* a delivery — where
they go, whether they charge, which hub they wait at — directly affects how quickly the *next* order gets fulfilled.
A bad post-delivery decision cascades: rider goes to a low-demand hub, sits idle for 20 minutes, meanwhile another
hub is drowning in orders. Multiply that across 500 riders and you've got a systemic supply-demand mismatch.

This algorithm is also the most technically interesting one in the system because it balances three competing concerns
(distance, demand, battery) with a single scoring function that adapts its behaviour in real time.

### The problem with simpler approaches

**Fixed hub assignment** — most systems permanently assign riders to a hub. After every delivery, the rider returns to
the same hub. Simple, but rigid. If Hub A has no orders and Hub C is drowning in demand, those idle vehicles at Hub A
can't help. You'd need manual rebalancing by ops.

**Nearest-hub routing** — slightly better. Rider goes to whichever hub is closest. But this creates imbalance: during
lunch rush, Hub A has 12 express orders with 1 rider, Hub B has 15 idle riders and no orders. A rider finishing near
Hub B goes to Hub B (nearest) — wasteful. Hub A is where they're needed.

**Nearest-hub + battery check** — add a rule: "if battery < 20%, go to nearest charger instead." This handles
charging but ignores demand entirely. And the hard cutoff creates a cliff: at 21% battery the rider ignores chargers
completely, at 19% they ignore demand completely. No middle ground.

### The solution

A scoring function that evaluates hubs and charging stations in the same candidate pool, with adaptive weights that
shift based on battery level — demand-heavy when battery is healthy, distance-heavy when it's low. No hard cutoffs,
just a smooth transition.

### What it solves

- **Supply distribution** — riders go to hubs proportional to real-time demand, not just proximity.
- **Express prioritisation** — express orders count 3x in the demand calculation, pulling riders to urgent hubs.
- **Prevents overstaffing** — demand pressure divides by `(available_riders + 1)`, so hubs with plenty of riders
  become less attractive.
- **Battery-aware routing** — low battery shifts the scoring toward distance; charging stations enter the pool below
  30% battery and compete naturally against hubs.
- **No charging loops** — after charging to full, demand dominates and hubs always win. A `CHARGING_PENALTY = 0.1`
  ensures charging stations never beat hubs when battery is healthy, even with zero demand everywhere.

### Why these numbers

A few design choices that might look arbitrary but have reasoning behind them:

- **EXPRESS_WEIGHT = 3.0** — express orders count 3x in demand. Not 2x (too weak — express hubs wouldn't attract
  riders strongly enough), not 5x (too strong — a single express order would outweigh 5 standard ones). 3x means
  a hub with 4 express orders has roughly the same pull as one with 12 standard orders, which felt like the right
  balance.
- **Normalization: distance / 50, pressure / 30** — both terms need to be in the same 0–1 range or one dominates.
  50 km is the upper bound for practical urban delivery distance. 30 is an empirical ceiling for demand pressure
  during peak hours (e.g. 40 express orders at a hub with 1 rider = pressure 60, but that's extreme). These are
  tunable — in production you'd calibrate them from real data.
- **CHARGING_PENALTY = 0.1** — small enough that a very close charger can still win when battery is critical, but
  large enough that chargers never beat hubs in normal conditions. Without it, a charger 1 km away would tie with a
  hub 1 km away (both have the same distance score, charger has demand = 0). The penalty breaks that tie in the
  hub's favour.
- **30% battery threshold for chargers** — below 30%, most EVs enter "low power" mode. This is the point where
  charging becomes a practical concern, not just a theoretical one.

### Limitations

- **Greedy per rider** — riders are scored one at a time. Five riders finishing simultaneously might all pick the same
  hub. A global optimizer (Hungarian algorithm / LP) would distribute better but adds real-time complexity.
- **Snapshot-based** — uses demand at the moment of decision. By the time the rider arrives, demand may have shifted.
- **Weight curve needs tuning** — the battery-to-weight mapping (e.g. <20% → W1=0.98) is based on reasoning, not
  real data. Production would need A/B testing.
- **No demand forecasting** — reacts to current pending orders, not predicted demand. A lunch rush could start at a
  different hub during the 10 minutes it takes to arrive.

---

## 3.2 Pseudo Logic

### Inputs

- **Rider** — current location (lat, lng) after completing delivery.
- **Vehicle battery %** — SoC from telemetry.
- **Hubs** — location, capacity, current vehicle count.
- **Charging stations** — location, available slots.
- **Pending orders** — status `CREATED`, split by EXPRESS / STANDARD.
- **Available riders per hub** — riders with status `AVAILABLE` at each hub.

### Algorithm

```
function allocatePostDelivery(rider):

    riderLocation = rider.currentLocation
    battery       = rider.vehicle.batteryPercent

    // Step 1: Adaptive weights from battery level
    if battery < 20%:
        W1 = 0.98
        W2 = 0.02  // Critical — get to closest option ASAP
    else if battery < 30%:
        W1 = 0.8
        W2 = 0.2   // Strongly prefer nearest
    else if battery < 50%:
        W1 = 0.6
        W2 = 0.4   // Distance-leaning but demand still matters
    else if battery < 80%:
        W1 = 0.4
        W2 = 0.6   // Balanced
    else:
        W1 = 0.2
        W2 = 0.8   // Healthy — follow demand

    // Step 2: Build candidate pool
    candidates = hubs.filter(hub -> currentVehicles < capacity)

    if battery <= 30%:
        candidates += chargingStations.filter(s -> availableSlots > 0)

    CHARGING_PENALTY = 0.1

    // Step 3: Score each candidate
    for each candidate in candidates:
        distance = haversine(riderLocation, candidate.location)

        if candidate.type == HUB:
            weightedDemand = (expressPending × 3.0) + (standardPending × 1.0)
            demandPressure = weightedDemand / (availableRiders + 1)

            // Normalize both terms to 0–1 range so they're comparable:
            //   distance / 50  → 50 km is the max practical distance in an urban area
            //   pressure / 30  → 30 is an upper bound for demand pressure in peak hours
            // Without normalization, raw distance (1–50) would dominate raw pressure (0–30)
            candidate.score = W1 × (distance / 50) - W2 × (demandPressure / 30)

        else if candidate.type == CHARGING:
            candidate.score = W1 × (distance / 50) + CHARGING_PENALTY

    // Step 4: Pick lowest score
    best = candidates.minBy(score)

    // Step 5: Fallback — all hubs full, pick nearest anyway
    if best is null:
        best = hubs.minBy(distance)

    // Step 6: Update state
    if best.type == HUB:
        rider.vehicle.hubId = best.id
        rider.status = AVAILABLE       // can be intercepted mid-route
        rider.vehicle.status = AVAILABLE
    else:
        rider.status = CHARGING
        // After charge → re-run allocation (battery full → hub always wins)

    return best
```

### Output

- **Winner** — hub or charging station with the lowest score.
- **Hub wins** → rider is `AVAILABLE` (can receive new orders mid-route to hub), vehicle's `hubId` updated.
- **Charger wins** → rider is `CHARGING` (unavailable), charges to full, then allocation re-runs (hub always wins).

### Implementation

This pseudo logic maps directly to the implemented `HubAllocationService.java` in the codebase. The service reads
`vehicle.getBattery()` from the database (populated via telemetry), computes adaptive W1/W2, builds the candidate
pool (hubs + charging stations when battery ≤ 30%), scores each candidate using Haversine for distance, and picks
the lowest score. The fallback (all hubs full → nearest hub) and state updates (rider/vehicle status) are all
implemented in the same transactional method.

---

## 3.3 Worked Examples

### Example 1 — Healthy battery (65%)

Battery 65% → W1=0.4, W2=0.6. Only hubs in pool.

| Candidate | Distance | Express | Standard | Riders | Score |
|-----------|----------|---------|----------|--------|-------|
| Hub A     | 3 km     | 8       | 5        | 2      | -0.169 |
| Hub B     | 1 km     | 0       | 3        | 15     | 0.004 |
| Hub C     | 5 km     | 12      | 10       | 1      | **-0.42** |

**Hub C wins** despite being farthest — 12 express orders with only 1 rider. Hub B loses despite being closest
because it has 15 riders and no express orders.

Hub A: demand=29, pressure=9.67, score = 0.4×(3/50) - 0.6×(9.67/30) = -0.169
Hub C: demand=46, pressure=23.0, score = 0.4×(5/50) - 0.6×(23/30) = -0.42

### Example 2 — Low battery (22%)

Battery 22% → W1=0.8, W2=0.2. Charging stations enter the pool.

| Candidate  | Type     | Distance | Score  |
|------------|----------|----------|--------|
| Hub A      | HUB      | 3 km     | -0.016 |
| Hub C      | HUB      | 5 km     | **-0.073** |
| Charger X  | CHARGING | 0.8 km   | 0.113  |

**Hub C still wins** — demand is high enough to beat the nearby charger. The `CHARGING_PENALTY` holds Charger X back.

But if Hub C had zero express orders:
- Hub A: -0.016, Hub C: 0.08, Charger X: 0.113
- **Hub A wins** — even with low battery, a hub with demand beats a plain charger.

Charger X only wins when all hubs have zero demand *and* are significantly farther away.

### Example 3 — Critical battery (15%), charger wins

Battery 15% → W1=0.98, W2=0.02. Chargers in pool. Hubs are far with low demand.

| Candidate  | Type     | Distance | Express | Standard | Riders | Score  |
|------------|----------|----------|---------|----------|--------|--------|
| Hub A      | HUB      | 8 km     | 1       | 1        | 3      | 0.156  |
| Hub B      | HUB      | 10 km    | 0       | 2        | 5      | 0.196  |
| Charger Y  | CHARGING | 1.2 km   | —       | —        | —      | **0.124** |

Hub A: demand = 1×3 + 1×1 = 4, pressure = 4/4 = 1.0, score = 0.98×(8/50) - 0.02×(1.0/30) = 0.1568 - 0.0007 = **0.156**

Hub B: demand = 0×3 + 2×1 = 2, pressure = 2/6 = 0.33, score = 0.98×(10/50) - 0.02×(0.33/30) = 0.196 - 0.0002 = **0.196**

Charger Y: score = 0.98×(1.2/50) + 0.1 = 0.024 + 0.1 = **0.124**

**Charger Y wins.** Both hubs are 8–10 km away with almost no demand. At 15% battery, the rider can't afford to
travel that far. The charger at 1.2 km is the safest call. This is exactly the scenario the adaptive weights are
designed for — when battery is critical and hubs are distant, distance dominates and the nearby charger surfaces.

Note: if Hub A were at 4 km instead of 8 km (same demand), its score would be 0.078 — beating the charger. The
algorithm doesn't blindly send riders to chargers at low battery. It only picks chargers when they're significantly
closer than any hub.

### Example 4 — After charging (100%)

Battery 100% → W1=0.2, W2=0.8. No chargers in pool (battery > 30%).

Even hypothetically, a charger's score = 0.2×(distance/50) + 0.1 = always positive. Any hub with demand scores
negative. **Hub always wins. No charging loop possible.**

---

## 3.4 Edge Cases (algorithm-specific)

**All hubs at capacity** — no candidates pass the capacity filter. Fallback: pick the nearest hub anyway and treat
capacity as a soft limit. The rider still needs somewhere to go — a slightly overcrowded hub is better than no
destination.

**Zero demand everywhere** — demand pressure is 0 for all hubs. Hub scores reduce to `W1 × (distance / 50)`.
Charger scores are `W1 × (distance / 50) + 0.1`. The `CHARGING_PENALTY` guarantees hubs always beat chargers at
equal distance when there's no demand incentive. Rider goes to the nearest hub and waits for orders. This is the
correct behaviour — no orders means the rider should be somewhere useful (a hub), not at a charger.

**No charging loops** — could a rider keep bouncing between chargers? No:
1. Chargers only enter the pool when battery ≤ 30%.
2. After charging, battery goes to 100% → chargers are excluded from the pool entirely.
3. Even if chargers were hypothetically in the pool, their score = W1×(dist/50) + 0.1 = always positive. Hubs with
   any demand score negative. Hub always wins.
4. Even with zero demand, the charging penalty makes chargers lose to equidistant hubs.

**Multiple riders finishing simultaneously** — this is the greedy limitation. Five riders each run the algorithm
independently. They might all pick the same high-demand hub. After the first rider arrives, available_riders at that
hub increases by 1, which lowers its demand pressure for the next evaluation — but only if the next rider's
allocation runs *after* the first rider's state update. In practice, the slight delay between deliveries provides
natural staggering. For truly simultaneous completions, a batch optimizer would be better.

**Charger very close but battery is healthy** — e.g. battery at 60%, charger is 0.5 km away, nearest hub is 3 km.
Chargers don't even enter the pool (battery > 30%). Even if they did: charger score = 0.4×(0.5/50) + 0.1 = 0.104.
Hub with any demand scores negative. Hub wins. The algorithm never wastes time at a charger when the rider doesn't
need one.

**Battery at exactly 30%** — the threshold boundary. Chargers enter the pool (≤ 30%), W1=0.8, W2=0.2. The rider
gets distance-heavy scoring with chargers as options. If a hub is close and has demand, the hub still wins. Chargers
only win when hubs are genuinely far away. The boundary isn't a cliff — it's a smooth transition because the weights
shift gradually across tiers.

**Stale battery data** — if telemetry reports battery = 45% but the real value is 28%, the algorithm uses 45% and
won't include chargers in the pool. The 50 km range buffer during rider allocation mitigates this — the rider has
enough range to reach some destination. Part 4 covers the staleness checks (5 min threshold, 20% range penalty)
that catch this at the data layer.

---

## 3.5 Future Enhancements

### Predictive battery management

Currently we check battery *at* allocation time. A smarter approach: estimate battery at the *end* of the delivery
(`remaining = current - trip_distance × drain_rate`) and pre-schedule charging if it would drop below 15%. We already
use a 50 km buffer during rider allocation, which mitigates most cases.

### Pre-positioning with demand forecasting

Post-delivery routing is reactive. A proactive version:

- Build a demand model per hub (features: day, hour, zone, weather, history).
- 15–30 min before predicted rush, move idle riders from overstaffed hubs to understaffed ones.
- Same scoring function — replace `current_pending` with:

```
effective_demand = current_pending + (forecast_weight × predicted_orders)
```

### Failure prevention

- **Hub overcrowding** — start routing to nearby hubs at 90% capacity instead of waiting for 100%.
- **Charger congestion** — if multiple riders head to the same station, pre-emptively route the next one elsewhere.
- **Rider fatigue** — after 4 hours or 15 deliveries, auto-set `ON_BREAK`.
- **Queue starvation** — if standard queue depth grows past TTL, shift consumers from express queue or alert ops.
