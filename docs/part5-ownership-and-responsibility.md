# Part 5: Ownership & Responsibility

## Who owns what

There are three clear ownership boundaries in this system. Each layer has a specific job, and when something goes
wrong, there's no ambiguity about who needs to fix it.

### Algorithm / System Owner

Owns the allocation logic — the scoring functions, weight curves, candidate filtering, and all the decision-making
code.

**Responsible for:**
- The rider allocation strategies (time-optimised for express, distance-optimised for standard).
- The post-delivery routing algorithm — adaptive weights (W1/W2), charging penalty, demand pressure calculation.
- Tuning constants: search radius (10 km), range buffer (50 km), express weight (3x), battery thresholds for
  weight tiers (20%, 30%, 50%, 80%).
- Monitoring algorithm quality — are riders being utilised well? Is average deadhead distance (rider-to-pickup)
  reasonable? Are charging detours happening too often or too rarely?
- Handling edge cases in code — all-hubs-full fallback, no-riders-available retry logic, breakdown re-allocation.

**If a rider gets sent to a hub 30 km away when there's one 2 km away with high demand, that's the algorithm
owner's problem.** The weights might be miscalibrated, the demand data might not be factored correctly, or the
scoring function has a bug.

### Vehicle / Hardware Data Layer

Owns the telemetry pipeline — making sure hardware signals arrive in the database accurately and on time.

**Responsible for:**
- The MQTT pipeline from vehicle to backend (broker, consumer service, DB writes).
- Sensor calibration — if the onboard system reports SoC as 65% but the real charge is 40%, that's a data layer
  problem, not an algorithm problem.
- Data validation — rejecting garbage values (e.g. GPS coordinates in the ocean, negative battery percentages,
  range values that exceed the vehicle's physical maximum).
- Maintaining `last_updated` timestamps on every telemetry record so the algorithm can detect staleness.
- Defining update frequencies — GPS every 10–15s, SoC every 30–60s, SoH daily.
- Alerting when a vehicle goes silent (no telemetry for 2+ minutes).

**If the algorithm reads `battery = 65%` but the real battery is 30%, that's the data layer's fault.** The algorithm
trusts what it reads from the database. It has staleness checks and conservative buffers, but it can't fix bad
sensor data.

### Operations

Owns the real-world constraints that the software operates within.

**Responsible for:**
- Hub configurations — capacity, location, service radius. If a hub is listed as capacity 50 but physically fits
  30 vehicles, that's an ops data problem.
- Charging station registry — locations, total slots. Ops keeps this up to date as stations are added or go offline.
- Fleet management — which vehicles are active, which are in maintenance, shift schedules for riders.
- Manual interventions — orders in the Dead Letter Queue (failed allocation after max retries), rider disputes,
  customer escalations.
- Setting operational thresholds — when to pull a vehicle for maintenance, maximum shift duration, break policies.

**If a charging station closes permanently but is still in the database, riders will get routed there and find
nothing.** That's an ops responsibility to update the station registry.

---

## Where the boundaries meet

| Scenario | Data Layer | Algorithm | Operations |
|----------|-----------|-----------|------------|
| Rider sent to wrong hub | — | Investigate scoring logic | — |
| Battery reading is wrong | Fix sensor / calibration | — | — |
| Hub at 100% capacity, riders still routed there | — | Check fallback logic | Verify hub capacity in DB |
| Vehicle stranded mid-delivery | Check if range data was accurate | Check if buffer was sufficient | Arrange recovery |
| Order stuck in DLQ | — | Check retry/allocation logic | Handle manually |
| Rider fatigue / accident | — | Check shift-limit enforcement | Review break policies |
| Charging station removed | — | — | Update station registry |
| Stale GPS causing bad allocation | Fix telemetry pipeline | Staleness check should catch it | — |

---

## Ensuring hardware data is correctly used

The algorithm doesn't blindly trust hardware data. There are multiple layers of protection:

**Staleness checks** — before using any signal, the algorithm checks `last_updated`:
- GPS older than 60 seconds → rider flagged as `low_confidence`, wider search radius applied.
- Battery data older than 5 minutes → 20% range penalty applied (`effective_range = reported × 0.8`).
- No telemetry for 2+ minutes → vehicle marked `STALE`, excluded from allocation.

**Conservative buffers** — the range check during rider allocation requires
`rangeKm >= trip_distance + 50 km buffer`. Even if the battery reading is slightly off, the rider won't be stranded.
This is intentionally generous.

**Worst-case defaults** — missing SoC is treated as low battery. Missing GPS excludes the rider entirely.
Missing SoH is assumed 100% (optimistic, but SoH degrades slowly and a brand-new vehicle is likely healthy).

**Validation at ingestion** — the telemetry consumer rejects obviously wrong data before it reaches the database:
- GPS coordinates outside the operating city's bounding box → dropped.
- Battery > 100% or < 0% → dropped.
- Range > vehicle's max spec → capped.

---

## Preventing bad algorithmic decisions

The system has guardrails at every decision point to prevent harm to vehicles, riders, or operations:

**Rider allocation guardrails:**
- Range filter prevents assigning trips the vehicle can't complete.
- Only `AVAILABLE` vehicles and riders are considered — no double-booking.
- If no candidate passes all filters, the order stays in the queue and retries. It doesn't force a bad assignment.

**Post-delivery routing guardrails:**
- Adaptive weights are conservative at low battery — at <20%, W1=0.98 makes distance dominate almost completely.
  The rider will go to the closest option, period.
- Charging penalty (0.1) ensures charging stations never win when battery is healthy, even with zero demand
  everywhere. A rider with 90% battery will never be sent to a charger.
- After charging to full, hubs always win. No charging loop is possible.
- All-hubs-full fallback assigns nearest hub anyway (soft capacity limit). The system never leaves a rider with
  no destination.

**Operational safeguards:**
- Vehicles in `MAINTENANCE` status are invisible to allocation. A broken vehicle can't receive orders.
- Riders marked `CHARGING` or `OFFLINE` are excluded from rider allocation. No orders assigned mid-charge.
- DLQ captures orders that fail repeatedly, so nothing is silently lost.

**Monitoring (what the algorithm owner should track):**
- Average deadhead distance — if rising, weights may need retuning.
- Charging detour frequency — too high means battery thresholds are too aggressive, too low means riders are being
  stranded.
- Hub utilisation variance — if some hubs are consistently overcrowded while others are empty, the demand scoring
  isn't working.
- DLQ depth — if growing, either there aren't enough riders or the allocation logic is too strict.
