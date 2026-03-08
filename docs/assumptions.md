# Assumptions

## Inputs & Data

- Pickup location (lat, lng) and drop location (lat, lng) are provided at the time of order creation. The system
  does not compute or suggest these — they come from the client app.
- Each rider is mapped to exactly one vehicle (1:1). A rider cannot operate without a vehicle, and a vehicle cannot
  have multiple riders simultaneously.
- Vehicle telemetry (SoC, GPS, estimated range) is available in the database, pushed by the vehicle hardware via
  an MQTT pipeline. The allocation algorithms read from the database, not from the vehicle directly.
- Charging station locations and slot availability are maintained in the system and kept up to date by operations.
- Hub data (location, capacity) is pre-configured and assumed to be accurate.

## Scale

- 50–250 hubs per city, each with capacity for up to ~250 vehicles.
- Fleet size in the thousands (one rider per vehicle).
- Peak load: 100+ orders per second during rush hours (lunch, dinner).
- 10 km search radius for finding candidate riders during allocation.
- 10 km service radius for counting pending orders "near" a hub when computing demand pressure.

## Algorithm Constants

These values are based on reasoning and would need tuning with real-world data in production:

- **Max practical urban distance: 50 km** — used to normalize distance to a 0–1 range in the scoring function.
- **Max practical demand pressure: 30** — used to normalize demand pressure to a 0–1 range.
- **Express order weight: 3.0** — each express order counts 3x a standard order in demand calculations.
- **Range buffer: 50 km** — during rider allocation, the vehicle must have at least 50 km more range than the trip
  requires. Generous, but prevents post-delivery strandings.
- **Charging penalty: 0.1** — small score added to charging stations so hubs are always preferred when battery is
  healthy.
- **Battery threshold for chargers: 30%** — charging stations only enter the candidate pool when vehicle battery
  is at or below 30%.
- **Average city speed: 25 km/h** — used in the routing service approximation for ETA calculations.
- **Road distance multiplier: 1.3x** — Haversine gives straight-line distance; real roads are roughly 1.3x longer
  in urban areas.

## Operational

- Riders heading back to a hub after a delivery are still marked `AVAILABLE`. They can be intercepted mid-route
  if a new order comes in and they're the best match. They don't have to reach the hub first.
- After charging completes, the post-delivery routing algorithm re-runs automatically. Since battery is now full,
  demand dominates and the rider is always routed to a hub.
- Hub capacity is a soft limit. If all hubs are at capacity, the system assigns the nearest hub anyway — a slightly
  overcrowded hub is better than leaving a rider with no destination.
- Broken vehicles are set to `MAINTENANCE` status and removed from the allocation pool until manually restored by
  operations.
- Rider status `CHARGING` means the rider is unavailable for new orders until charging is complete.

## External Services

- **Routing / Maps**: currently approximated using Haversine distance with a 1.3x road multiplier and 25 km/h
  average speed for ETA. In production, this would use Google Maps Distance Matrix API for real-time traffic-aware
  routing. The `RoutingService` interface allows swapping providers without changing allocation logic.
- **Order queuing**: designed for SQS with two queues (Express and Standard). Express gets 3–5 consumers with
  shorter retry windows; Standard gets 2–3 consumers with longer windows. Not implemented in the current codebase
  but described in the system design.

## What is NOT covered

- User authentication and authorization.
- Payment processing.
- Customer-facing order tracking UI.
- Multi-city / multi-region deployment.
- Rider onboarding and shift management.
- Return flow for cancelled orders after pickup.

These are out of scope for this assignment, which focuses on allocation algorithms and system design.
