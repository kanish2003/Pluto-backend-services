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

@Service("standardRiderService")
@RequiredArgsConstructor
public class StandardRiderServiceImpl implements RiderService {
    private static final double SEARCH_RADIUS_KM = 10.0;
    private static final double RANGE_BUFFER_KM = 50.0;

    private final OrderRepository orderRepository;
    private final LocationRepository locationRepository;
    private final RiderRepository riderRepository;
    private final VehicleRepository vehicleRepository;
    private final RoutingService routingService;

    @Override
    @Transactional
    public Order allocateRider(Long orderId, Long pickupLocationId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new RuntimeException("Order not found: " + orderId));

        LocationEntity pickupLocation = locationRepository.findById(pickupLocationId)
                .orElseThrow(() -> new RuntimeException("Pickup location not found: " + pickupLocationId));

        LocationEntity dropLocation = locationRepository.findById(order.getDropLocationId())
                .orElseThrow(() -> new RuntimeException("Drop location not found: " + order.getDropLocationId()));

        double pickupToDropKm = haversine(pickupLocation, dropLocation);

        List<RiderEntity> availableRiders = riderRepository.findByStatus(RiderStatus.AVAILABLE);

        record Candidate(RiderEntity rider, VehicleEntity vehicle, LocationEntity location, double riderToPickupKm) {}

        List<Candidate> candidates = availableRiders.stream()
                .filter(r -> r.getVehicleId() != null && r.getCurrentLocationId() != null)
                .map(r -> {
                    VehicleEntity vehicle = vehicleRepository.findById(r.getVehicleId()).orElse(null);
                    LocationEntity riderLocation = locationRepository.findById(r.getCurrentLocationId()).orElse(null);
                    if (vehicle == null || riderLocation == null) return null;
                    if (vehicle.getStatus() != VehicleStatus.AVAILABLE) return null;

                    double riderToPickupKm = haversine(riderLocation, pickupLocation);
                    return new Candidate(r, vehicle, riderLocation, riderToPickupKm);
                })
                .filter(Objects::nonNull)
                .filter(c -> c.riderToPickupKm <= SEARCH_RADIUS_KM)
                .filter(c -> c.vehicle.getRangeKm() >= (c.riderToPickupKm + pickupToDropKm + RANGE_BUFFER_KM))
                .collect(Collectors.toList());

        if (candidates.isEmpty()) {
            throw new RuntimeException("No available rider for order: " + orderId);
        }

        // Distance-optimised: pick minimum pickup distance
        Candidate best = candidates.stream()
                .min(Comparator.comparingDouble(c -> 
                        routingService.getDistance(c.location, pickupLocation)))
                .orElseThrow();

        order.setRiderId(best.rider.getId());
        order.setStatus(OrderStatus.ASSIGNED);
        orderRepository.save(order);

        best.vehicle.setStatus(VehicleStatus.IN_USE);
        vehicleRepository.save(best.vehicle);

        best.rider.setStatus(RiderStatus.ON_DELIVERY);
        riderRepository.save(best.rider);

        return Order.builder()
                .id(order.getId())
                .riderId(order.getRiderId())
                .clientId(order.getClientId())
                .pickupId(order.getPickupId())
                .dropLocationId(order.getDropLocationId())
                .status(order.getStatus())
                .priority(order.getPriority())
                .createdAt(order.getCreatedAt())
                .pickupTime(order.getPickupTime())
                .deliveryTime(order.getDeliveryTime())
                .build();
    }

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