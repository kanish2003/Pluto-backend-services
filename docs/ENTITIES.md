# Pluto – Entity Definitions

Entities are defined first; services and APIs will use these shapes.  
Scale assumptions (hubs, vehicles, orders) will be documented separately.

---

## Enums

**OrderStatus**

- `CREATED` — Order created but not assigned
- `ASSIGNED` — Rider assigned
- `RIDER_EN_ROUTE_PICKUP` — Rider going to pickup point
- `PICKED_UP` — Order collected from pickup point
- `OUT_FOR_DELIVERY` — Rider heading to drop location
- `DELIVERED` — Successfully delivered
- `CANCELLED` — Cancelled by client/system
- `FAILED` — Delivery attempt failed

**RiderStatus**

- `OFFLINE` — Rider not active
- `AVAILABLE` — Ready for new orders
- `ASSIGNED` — Order assigned but not picked
- `ON_DELIVERY` — Currently delivering
- `ON_BREAK` — Temporarily unavailable

**ClientAddressLabel**

- `HOME`
- `WORK`
- `OFFICE`
- `OTHER`

**VehicleStatus**

- `AVAILABLE`
- `IN_USE`
- `MAINTENANCE`
- `INACTIVE`

---

## 1. Location

| Attribute | Type   |
|-----------|--------|
| `id`      | long   |
| `lat`     | float  |
| `lng`     | float  |
| `address` | string |

---

## 2. PickupPoint (base pickup entity)

This table stores all pickup sources (store, warehouse, dark store) in a single table with discriminator `type`.

| Attribute            | Type        | Description             |
|----------------------|-------------|-------------------------|
| `id`                 | long        | Unique identifier.      |
| `location_id`        | long        | Reference to Location.  |
| `name`               | string      | Store / warehouse name. |
| `type`               | String      |                         |
| `operating_hours`    | string/json | Working hours.          |
| `contact_number`     | string      | Support contact.        |
| `created_at`         | datetime    | Creation time.          |

---

## 3. Hub

| Attribute          | Type |
|--------------------|------|
| `id`               | long |
| `location_id`      | long |
| `capacity`         | int  |
| `current_vehicles` | int  |

---

## 4. Vehicle

| Attribute      | Type          |
|----------------|---------------|
| `id`           | long          |
| `type`         | string        |
| `plate_number` | string        |
| `hub_id`       | long          |
| `battery`      | long          |
| `range`        | long          |
| `status`       | VehicleStatus |

---

## 5. Rider

| Attribute             | Type        |
|-----------------------|-------------|
| `id`                  | long        |
| `name`                | string      |
| `phone`               | string      |
| `vehicle_id`          | long        |
| `current_location_id` | long        |
| `status`              | RiderStatus |

---

## 6. Client

| Attribute           | Type     |
|---------------------|----------|
| `id`                | long     |
| `name`              | string   |
| `phone`             | string   |
| `email`             | string   |
| `client_address_id` | long     |
| `created_at`        | datetime |
| `updated_at`        | datetime |

---

## 7. ClientAddress

| Attribute     | Type               |
|---------------|--------------------|
| `id`          | long               |
| `client_id`   | long               |
| `location_id` | long               |
| `label`       | ClientAddressLabel |
| `is_default`  | boolean            |

`label`: HOME / WORK / OFFICE / OTHER.

---

## 8. Order

| Attribute          | Type        |
|--------------------|-------------|
| `id`               | long        |
| `rider_id`         | long        |
| `client_id`        | long        |
| `pickup_id`        | long        |
| `drop_location_id` | long        |
| `status`           | OrderStatus |
| `created_at`       | datetime    |
| `pickup_time`      | datetime    |
| `delivery_time`    | datetime    |

---

## 9. Summary

| Entity        | Purpose                                                                                                                                        |
|---------------|------------------------------------------------------------------------------------------------------------------------------------------------|
| Location      | id, lat, lng, address, type.                                                                                                                   |
| PickupPoint   | id, location_id, name, type (STORE/WAREHOUSE/DARK_STORE), status, operating_hours, contact_number, max_order_capacity, created_at, updated_at. |
| Hub           | id, location_id, capacity.                                                                                                                     |
| Vehicle       | id, type, plate_number, hub_id, status.                                                                                                        |
| Rider         | id, name, phone, vehicle_id, current_location_id, status.                                                                                      |
| Client        | id, name, phone, email, client_address_id, created_at, updated_at.                                                                             |
| ClientAddress | id, client_id, location_id, label (HOME/WORK/OTHER), is_default.                                                                               |
| Order         | id, rider_id, client_id, pickup_id, drop_location, order_size, priority, status, created_at, pickup_time, delivery_time.                       |

Next: lock any naming or attribute changes, then document **Hub Allocation Service** and **Route Optimization Service
** (inputs, outputs, and how they use these entities).
