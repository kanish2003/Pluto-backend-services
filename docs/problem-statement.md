# Problem Statement

Backend systems and algorithm design assignment for **Pluto**, a last-mile logistics platform that owns its whole delivery ecosystem: its own electric vehicles, riders and hubs (each hub holds up to ~250 vehicles and ~300 riders).

## Objective

Design the backend systems and core algorithms that power the network, focusing on:

- Vehicle allocation to delivery partners
- Real-time decision-making using hardware telemetry
- Operational reliability at scale

The brief asks for clear thinking, structured design and algorithmic depth, not production-ready code.

## Parts

| Part | Asked for | Answer |
|---|---|---|
| 1. Product & system approach | Major components, backend services, how they interact, scale assumptions, data ownership | [Part 1](part1-product-and-system-approach.md) |
| 2. Vehicle allocation backend | Inputs, outputs and constraints (availability, battery, range, demand, SLAs); when allocation happens, static vs dynamic, handling delays, breakdowns and cancellations; candidate strategies (greedy, priority matching, cost-function optimisation, constraint scheduling, predictive) | [Part 2](part2-vehicle-allocation-backend.md) |
| 3. Algorithm deep dive | One core algorithm: why it was chosen, what it solves, limitations, pseudo logic, edge cases, predictive logic | [Part 3](part3-algorithms-deep-dive.md) |
| 4. Hardware–software integration | How telemetry flows in, update frequency, stale or missing data, and how allocation uses it | [Part 4](part4-hardware-software-integration.md) |
| 5. Ownership & responsibility | Algorithm owner vs hardware data layer vs operations; preventing bad decisions from harming vehicles or operations | [Part 5](part5-ownership-and-responsibility.md) |

### Edge cases the design must handle

- No available vehicles at a dark store
- Vehicles with low battery mid-shift
- Sudden spike in orders
- Vehicle breakdowns
- Delivery partner no-shows
- Charging station unavailability

### Hardware signals available

State of Charge (SoC), State of Health (SoH), battery temperature, estimated range left, vehicle GPS location, and charging station locations and availability.
