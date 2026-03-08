package com.pluto.service.impl;

import com.pluto.dto.Order;
import com.pluto.entity.*;
import com.pluto.enums.OrderStatus;
import com.pluto.enums.RiderStatus;
import com.pluto.enums.VehicleStatus;
import com.pluto.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.validation.constraints.NotNull;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@Service("quickCommerceRiderService")
@RequiredArgsConstructor
public class QuickCommerceRiderServiceImpl implements RiderService {

    // Allocation constraints from logic context
    private static final double SEARCH_RADIUS_KM = 10.0;
    private static final double RANGE_BUFFER_KM = 50.0;

    // Repositories and external service assumed to be injected
    private final OrderRepository orderRepository;
    private final LocationRepository locationRepository;
    private final RiderRepository riderRepository;
    private final VehicleRepository vehicleRepository;
    private final RoutingService routingService; // External API (e.g., Google Maps)

    @Override
    @Transactional
    public Order allocateRider(Long orderId, Long pickupLocationId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new RuntimeException("Order not found: " + orderId));

        LocationEntity pickupLocation = locationRepository.findById(pickupLocationId)
                .orElseThrow(() -> new RuntimeException("Pickup location not found: " + pickupLocationId));

        // Step 4: Retrieve drop location (order -> drop_location_id -> Location)
        LocationEntity dropLocation = locationRepository.findById(order.getDropLocationId())
                .orElseThrow(() -> new RuntimeException("Drop location not found: " + order.getDropLocationId()));

        // Step 5: ETA and distance for shared leg (pickup -> drop) via routing service
        double pickupToDropEta = routingService.getEta(pickupLocation, dropLocation);
        double pickupToDropKm = routingService.getDistance(pickupLocation, dropLocation);

        // Step 6: Fetch all available riders
        List<RiderEntity> availableRiders = riderRepository.findByStatus(RiderStatus.AVAILABLE);

        // Step 7: For each rider, resolve vehicle and location, pre-filter with Haversine (no API calls yet)
        // Record used for pre-filtering
        record Candidate(RiderEntity rider, VehicleEntity vehicle, LocationEntity location, double riderToPickupKm) {}

        List<Candidate> candidates = availableRiders.stream()
                // Basic state validation
                .filter(r -> r.getVehicleId() != null && r.getCurrentLocationId() != null)
                .map(r -> {
                    VehicleEntity vehicle = vehicleRepository.findById(r.getVehicleId()).orElse(null);
                    LocationEntity riderLocation = locationRepository.findById(r.getCurrentLocationId()).orElse(null);
                    
                    if (vehicle == null || riderLocation == null) return null;
                    
                    // Vehicle must also be available
                    if (vehicle.getStatus() != VehicleStatus.AVAILABLE) return null;

                    // Calculate straight-line distance (cheap)
                    double riderToPickupKm = haversine(riderLocation, pickupLocation);
                    
                    return new Candidate(r, vehicle, riderLocation, riderToPickupKm);
                })
                .filter(Objects::nonNull)
                // Filter by max search radius
                .filter(c -> c.riderToPickupKm <= SEARCH_RADIUS_KM)
                // Filter by vehicle range: (Rider -> Pickup + Pickup -> Drop + Buffer) must be less than vehicle range
                .filter(c -> c.vehicle.getRangeKm() >= (c.riderToPickupKm + pickupToDropKm + RANGE_BUFFER_KM))
                .collect(Collectors.toList());

        if (candidates.isEmpty()) {
            throw new RuntimeException("No available rider for order: " + orderId);
        }

        // Step 8-9: Get exact ETA via routing service, pick minimum total ETA
        Candidate best = candidates.stream()
                .min(Comparator.comparingDouble(c -> {
                    // Actual road distance/time calculation (expensive API call)
                    double riderToPickupEta = routingService.getEta(c.location, pickupLocation);
                    // Rank by total time (Rider->Pickup + Pickup->Drop)
                    return riderToPickupEta + pickupToDropEta;
                }))
                .orElseThrow(); // Should never throw due to candidates.isEmpty() check above

        // Step 10-14: Update order, vehicle, rider and persist
        order.setRiderId(best.rider.getId());
        order.setStatus(OrderStatus.ASSIGNED);
        orderRepository.save(order);

        best.vehicle.setStatus(VehicleStatus.IN_USE);
        vehicleRepository.save(best.vehicle);

        best.rider.setStatus(RiderStatus.ON_DELIVERY);
        riderRepository.save(best.rider);

        // Step 15: Return updated order builder object as requested by code
        return Order.builder()
                .id(order.getId())
                .riderId(order.getRiderId())
                .clientId(order.getClientId())
                .pickupId(order.getPickupId())
                .dropLocationId(order.getDropLocationId())
                .status(order.getStatus())
                .createdAt(order.getCreatedAt())
                .pickupTime(order.getPickupTime())
                .deliveryTime(order.getDeliveryTime())
                .build();
    }

    // Haversine formula implementation identical to HubAllocationService
    private double haversine(@NotNull LocationEntity from, @NotNull LocationEntity to) {
        double earthRadiusKm = 6371.0;
        double dLat = Math.toRadians(to.getLat() - from.getLat());
        double dLng = Math.toRadians(to.getLng() - from.getLng());
        
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                 + Math.cos(Math.toRadians(from.getLat())) * Math.cos(Math.toRadians(to.getLat()))
                 * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return earthRadiusKm * c;
    }
}