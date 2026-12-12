# Pluto – EV Delivery Fleet Allocation Backend

System design and reference implementation of the backend for an electric-vehicle delivery fleet: assigning riders to orders, routing them to a hub or a charger after each delivery, and re-allocating when a vehicle breaks down. Written in response to Pluto's backend design assignment; see the [problem statement](docs/problem-statement.md).

**Stack:** Java 17 · Spring Boot · Spring Data JPA · PostgreSQL · Lombok · Micrometer Tracing · Google Maps routing (behind an interface)

## Highlights

- **Greedy rider allocation with the Strategy pattern.** `RiderServiceFactory` picks the allocator by order priority: express orders go to the *fastest* available rider (`QuickCommerceRiderServiceImpl`), standard orders to the *nearest* one (`StandardRiderServiceImpl`). Riders are pre-filtered by rider and vehicle availability and a 10 km Haversine radius before any routing API call.
- **Battery-aware post-delivery routing.** After each drop, `HubAllocationService` scores every hub and charging station with a cost function whose weights shift across five battery tiers, from distance-first when the battery is critical to demand-first when it is full:

  | Battery | Distance weight | Demand weight |
  |---|---|---|
  | < 20% | 0.98 | 0.02 |
  | 20–30% | 0.80 | 0.20 |
  | 30–50% | 0.60 | 0.40 |
  | 50–80% | 0.40 | 0.60 |
  | ≥ 80% | 0.20 | 0.80 |

  Hub demand counts pending express orders three times as heavily as standard ones. Chargers are considered only at 30% battery or below, with a small penalty for the charging stop.
- **Priority queues.** The design puts separate express and standard queues (SQS) between the Order Service and Rider Allocation, with retries and a dead-letter queue, so order spikes never block allocation.
- **Breakdown handling.** Re-allocation differs before and after pickup: before pickup the order goes back to the queue, after pickup a nearby rider is sent to the stranded package.

## Architecture

| Service | Responsibility |
|---|---|
| Order Service | Accepts orders and publishes them by priority |
| Rider Allocation Service | Matches an order to a rider (strategy per priority) |
| Post-Delivery Routing Service | Sends a free rider to the best hub or charger |
| Breakdown & Re-allocation Service | Recovers orders when a vehicle fails |

**REST API** (`/api`)

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/orders` | Create an order |
| `POST` | `/rider-allocation/{orderId}` | Allocate a rider to an order |
| `POST` | `/vehicle-breakdown` | Report a breakdown and re-allocate |
| `PATCH` | `/orders/{id}/status` | Update order status |

## Project layout

```
src/main/java/com/pluto
├── controller    REST endpoints
├── service       Order, rider allocation (strategy + factory), routing
│   ├── allocation  Battery-aware hub / charger allocation
│   └── impl        Express and standard allocators, Google Maps routing
├── entity        Rider, Vehicle, Hub, ChargingStation, Order, Location, ...
├── repository    Spring Data JPA repositories
├── dto / enums
```

## Design documents

The full design, with diagrams, worked examples and edge cases, is in [`docs/`](docs):

| Document | Covers |
|---|---|
| [Problem statement](docs/problem-statement.md) | The assignment brief and what each part asks for |
| [System design](docs/pluto-system-design.md) | High-level flow, services, queues, data ownership |
| [Part 1 – Product & system approach](docs/part1-product-and-system-approach.md) | Components, service interactions, order lifecycle |
| [Part 2 – Vehicle allocation backend](docs/part2-vehicle-allocation-backend.md) | Allocation inputs, constraints and strategies |
| [Part 3 – Algorithms deep dive](docs/part3-algorithms-deep-dive.md) | Adaptive scoring, pseudo logic, worked examples |
| [Part 4 – Hardware–software integration](docs/part4-hardware-software-integration.md) | Vehicle telemetry, update frequency, stale data |
| [Part 5 – Ownership & responsibility](docs/part5-ownership-and-responsibility.md) | Team boundaries and safeguards |
| [Entities](docs/ENTITIES.md) · [Assumptions](docs/assumptions.md) | Data model and scope |

## Status

This is a design-focused reference implementation: the services, entities and algorithms are written out to show how the system fits together. The databases, queues and Maps API key are not provisioned, so the application does not start as-is.
