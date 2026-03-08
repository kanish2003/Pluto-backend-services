# Part 4: Hardware–Software Integration

## Which signals we use and where

Our vehicles stream telemetry data continuously. Here's how each signal feeds into the backend and what decisions it
drives.

| Signal | Where it's used | What it influences |
|--------|----------------|--------------------|
| **SoC (State of Charge)** | Post-delivery routing, rider allocation | Adaptive weights (W1/W2) in hub allocation; range filter in rider allocation |
| **Estimated range (km)** | Rider allocation | Candidate filtering — vehicle rejected if range < trip distance + buffer |
| **GPS location** | Rider allocation, post-delivery routing, breakdown handling | Distance calculations (Haversine), rider-to-pickup ETA, rider's current position |
| **SoH (State of Health)** | Range estimation | Degrades the effective range — a battery at 70% SoH with 50% SoC gives less real range than a healthy battery at 50% SoC |
| **Battery temperature** | Safety gating | If temperature exceeds safe threshold, vehicle is pulled from the candidate pool entirely |
| **Charging station availability** | Post-delivery routing | Stations with `available_slots = 0` are excluded from candidate pool |

---

## How data flows into the backend

Vehicles push telemetry over **MQTT** (lightweight, designed for IoT) to a message broker. A consumer service reads
these messages and updates the database in near-real-time.

```
Vehicle (onboard hardware)
    → MQTT broker (e.g. AWS IoT Core)
        → Telemetry Consumer Service
            → DB update (vehicles table: battery, range_km, GPS)
            → DB update (locations table: lat, lng for rider's current position)
```

The backend services (rider allocation, hub allocation) never talk to the vehicle directly. They read from the
database. This decouples hardware from business logic — if the telemetry pipeline changes, the allocation algorithms
don't care.

---

## Update frequency

Not every signal needs the same frequency:

| Signal | Update interval | Why |
|--------|----------------|-----|
| GPS location | Every 10–15 seconds | Needed for live tracking and accurate distance calculations during allocation |
| SoC / range | Every 30–60 seconds | Battery doesn't change fast enough to warrant higher frequency |
| SoH | Once per day (or on startup) | Changes slowly over weeks/months — daily is plenty |
| Battery temperature | Every 30 seconds | Needs to be responsive for safety, but not as frequent as GPS |
| Charging station slots | Event-driven | Updated when a vehicle plugs in or unplugs — no polling needed |

GPS is the most frequent because allocation decisions depend heavily on knowing exactly where riders are. Battery
signals are less frequent because SoC moves slowly — a 30-second-old reading is still accurate enough for routing
decisions.

---

## Handling stale or missing data

Telemetry isn't guaranteed. Vehicles lose connectivity, sensors glitch, updates get delayed. Here's how we handle it:

**Stale data** — every telemetry record carries a `last_updated` timestamp. Before using any signal in allocation:
- If GPS is older than **60 seconds**, fall back to the last known position but flag the rider as `low_confidence`.
  The allocation still works, but we widen the search radius slightly to account for the position uncertainty.
- If battery data is older than **5 minutes**, treat the vehicle as having lower range than reported. Apply a 20%
  penalty: `effective_range = reported_range × 0.8`. Better to be conservative than strand a rider.

**Missing data** — if a vehicle has never reported a signal (e.g. new vehicle, sensor failure):
- Missing GPS → rider is excluded from allocation. Can't calculate distance without a location.
- Missing battery/SoC → treated as low battery (worst-case assumption). Vehicle gets filtered out of rider allocation
  but could still be routed to a nearby charging station during hub allocation.
- Missing SoH → assume 100% (optimistic, but SoH degrades slowly and a fresh vehicle is likely healthy).

**Connectivity loss** — if a vehicle stops sending telemetry entirely for more than 2 minutes, the system marks it
as `STALE`. The rider remains in whatever state they were in, but new orders won't be allocated to them until
telemetry resumes. This prevents allocating orders to vehicles that might be stuck in a tunnel, underground parking,
or turned off.

---

## How the allocation algorithm uses this data

### During rider allocation (pre-delivery)

Three hardware signals directly affect candidate filtering and scoring:

1. **GPS location** — used to compute Haversine distance from rider to pickup point. Riders outside the 10 km search
   radius are filtered out before any expensive routing API calls.

2. **Estimated range** — the candidate filter checks `vehicle.rangeKm >= (riderToPickup + pickupToDrop + 50 km buffer)`.
   If the vehicle can't complete the full trip with buffer left over, it's rejected. This prevents mid-delivery
   strandings.

3. **Vehicle status** — only `AVAILABLE` vehicles are considered. Vehicles with status `MAINTENANCE`, `IN_USE`, or
   `CHARGING` are skipped entirely.

### During post-delivery routing (hub allocation)

Battery level is the central hardware signal here. It drives the entire weight system:

```
battery < 20%  → W1=0.98, W2=0.02  (almost pure distance — get to nearest option)
battery < 30%  → W1=0.8,  W2=0.2   (distance-heavy, chargers enter pool)
battery < 50%  → W1=0.6,  W2=0.4   (distance-leaning)
battery < 80%  → W1=0.4,  W2=0.6   (balanced)
battery >= 80% → W1=0.2,  W2=0.8   (demand-heavy — battery is fine, go where needed)
```

When battery drops below 30%, charging stations join the candidate pool alongside hubs. The scoring naturally picks
the best option — a nearby charger if distance matters more, or a hub with demand if the battery can handle it.

After charging completes (battery → 100%), W2 dominates and hubs always win. The rider returns to productive work
instead of looping between chargers.

### During breakdown handling

GPS is critical here. When a breakdown is reported:
- The vehicle's last GPS position determines whether the rider has already picked up the parcel.
- If post-pickup: the new rider is routed to the **stranded rider's GPS location** (not the original pickup point)
  to collect the parcel and continue delivery.
- If pre-pickup: the order resets and a new rider is allocated from the original pickup point.

---

## Concrete example: a single delivery lifecycle

1. **Order created** — rider allocation runs. System reads GPS from 3 nearby riders, checks their vehicles'
   `rangeKm` against the trip distance (pickup + drop + 50 km buffer). Rider B's vehicle has 25 km range for a 30 km
   trip — rejected. Rider A and C qualify. Rider A has lower total ETA — assigned.

2. **Mid-delivery** — Rider A's vehicle streams GPS every 10s (for live tracking) and SoC every 30s. SoC shows
   battery dropping from 45% to 38% during the trip. No action needed — delivery continues.

3. **Delivery completed** — hub allocation triggers. Battery is at 35% → W1=0.6, W2=0.4. Three hubs and one
   charging station scored. Hub C has high demand (score: -0.18), charging station is 0.5 km away (score: 0.16).
   Hub C wins — battery is above 30%, demand matters more.

4. **Next delivery completed** — battery is now at 22% → W1=0.8, W2=0.2. Chargers enter the pool. Nearest charger
   is 1.2 km (score: 0.119). Best hub is 4 km with moderate demand (score: -0.01). Hub still wins narrowly.

5. **Another delivery** — battery at 12% → W1=0.98, W2=0.02. Nearest charger is 0.8 km (score: 0.116). Best hub is
   3 km with high demand (score: 0.044). **Charger wins** — battery is critically low, distance dominates.

6. **Charging complete** — battery at 100% → W1=0.2, W2=0.8. Chargers excluded (battery > 30%). Rider routed to hub
   with highest demand. Back to productive work.
