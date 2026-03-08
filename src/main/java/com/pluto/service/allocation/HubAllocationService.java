package com.pluto.service.allocation;

import com.pluto.entity.*;
import com.pluto.enums.OrderPriority;
import com.pluto.enums.OrderStatus;
import com.pluto.enums.RiderStatus;
import com.pluto.enums.VehicleStatus;
import com.pluto.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
public class HubAllocationService {

    private final RiderRepository riderRepository;
    private final LocationRepository locationRepository;
    private final VehicleRepository vehicleRepository;
    private final HubRepository hubRepository;
    private final OrderRepository orderRepository;
    private final ChargingStationRepository chargingStationRepository;

    // Constants for allocation algorithm
    private static final double EXPRESS_WEIGHT = 3.0;
    private static final double STANDARD_WEIGHT = 1.0;
    private static final double MAX_DIST_KM = 50.0;
    private static final double CHARGING_PENALTY = 0.1;
    private static final double MAX_PRESSURE = 30.0;

    @Transactional
    public void allocateHub(Long riderId) {
        RiderEntity rider = riderRepository.findById(riderId)
                .orElseThrow(() -> new RuntimeException("Rider not found: " + riderId));

        LocationEntity riderLocation = locationRepository.findById(rider.getCurrentLocationId())
                .orElseThrow(() -> new RuntimeException("Rider location not found: " + rider.getCurrentLocationId()));

        VehicleEntity vehicle = vehicleRepository.findById(rider.getVehicleId())
                .orElseThrow(() -> new RuntimeException("Vehicle not found: " + rider.getVehicleId()));

        long battery = vehicle.getBattery();

        // Step 1: Adaptive weights from battery level
        double w1, w2;
        if (battery < 20) {
            w1 = 0.98;
            w2 = 0.02;
        } else if (battery < 30) {
            w1 = 0.8;
            w2 = 0.2;
        } else if (battery < 50) {
            w1 = 0.6;
            w2 = 0.4;
        } else if (battery < 80) {
            w1 = 0.4;
            w2 = 0.6;
        } else {
            w1 = 0.2;
            w2 = 0.8;
        }

        // Global pending order counts
        long expressPending = orderRepository.countByStatusAndPriority(OrderStatus.CREATED, OrderPriority.EXPRESS);
        long standardPending = orderRepository.countByStatusAndPriority(OrderStatus.CREATED, OrderPriority.STANDARD);
        double weightedDemand = expressPending * EXPRESS_WEIGHT + standardPending * STANDARD_WEIGHT;

        // Step 2: Build candidate pool
        List<ScoredCandidate> candidates = new ArrayList<>();

        List<HubEntity> hubs = hubRepository.findAll();
        for (HubEntity hub : hubs) {
            if (vehicleRepository.countByHubId(hub.getId()) >= hub.getCapacity()) continue;

            LocationEntity hubLocation = locationRepository.findById(hub.getLocationId()).orElse(null);
            if (hubLocation == null) continue;

            double distance = haversine(riderLocation, hubLocation);
            int availableRiders = riderRepository.countByHubIdAndStatus(hub.getId(), RiderStatus.AVAILABLE);
            double demandPressure = weightedDemand / (availableRiders + 1);
            double score = w1 * (distance / MAX_DIST_KM) - w2 * (demandPressure / MAX_PRESSURE);

            candidates.add(new ScoredCandidate(hub.getId(), true, score, distance));
        }

        // Charging stations enter the pool only when battery <= 30%
        if (battery <= 30) {
            List<ChargingStationEntity> stations = chargingStationRepository.findAll();
            for (ChargingStationEntity station : stations) {
                if (station.getAvailableSlots() <= 0) continue;

                LocationEntity stationLocation = locationRepository.findById(station.getLocationId()).orElse(null);
                if (stationLocation == null) continue;

                double distance = haversine(riderLocation, stationLocation);
                double score = w1 * (distance / MAX_DIST_KM + CHARGING_PENALTY);

                candidates.add(new ScoredCandidate(station.getId(), false, score, distance));
            }
        }

        // Step 4: Pick lowest score
        ScoredCandidate best = candidates.stream()
                .min(Comparator.comparingDouble(ScoredCandidate::score))
                .orElse(null);

        // Step 5: Fallback - all hubs full, pick nearest hub anyway
        if (best == null) {
            best = hubs.stream()
                    .map(h -> {
                        LocationEntity hubLoc = locationRepository.findById(h.getLocationId()).orElse(null);
                        if (hubLoc == null) return null;
                        double dist = haversine(riderLocation, hubLoc);
                        return new ScoredCandidate(h.getId(), true, dist, dist);
                    })
                    .filter(c -> c != null)
                    .min(Comparator.comparingDouble(ScoredCandidate::distance))
                    .orElseThrow(() -> new RuntimeException("No hubs available in the system"));
        }

        // Step 6: Update state
        if (best.isHub()) {
            vehicle.setHubId(best.id());
            vehicle.setStatus(VehicleStatus.AVAILABLE);
            vehicleRepository.save(vehicle);

            rider.setStatus(RiderStatus.AVAILABLE);
            riderRepository.save(rider);
        } else {
            rider.setStatus(RiderStatus.CHARGING);
            riderRepository.save(rider);
        }
    }

    private record ScoredCandidate(Long id, boolean isHub, double score, double distance) {}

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