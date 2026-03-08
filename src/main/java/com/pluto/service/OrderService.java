package com.pluto.service;

import com.pluto.dto.Order;
import com.pluto.dto.OrderRequest;
import com.pluto.entity.OrderEntity;
import com.pluto.enums.OrderPriority;
import com.pluto.enums.OrderStatus;
import com.pluto.repository.OrderRepository;
import com.pluto.repository.RiderRepository;
import com.pluto.repository.VehicleRepository;
import com.pluto.repository.PickupPointRepository;
import com.pluto.entity.RiderEntity;
import com.pluto.entity.VehicleEntity;
import com.pluto.entity.PickupPointEntity;
import com.pluto.enums.RiderStatus;
import com.pluto.enums.VehicleStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import javax.validation.constraints.NotNull;
import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final VehicleRepository vehicleRepository;
    private final PickupPointRepository pickupPointRepository;

    @Lazy
    private final RiderServiceFactory riderServiceFactory;

    // Assuming hubAllocationService exists
    // private final HubAllocationService hubAllocationService;

    public Order createOrder(@NotNull OrderRequest request) {

        OrderEntity order = new OrderEntity();
        order.setClientId(request.getClientId());
        order.setPickupId(request.getPickupId());
        order.setDropLocationId(request.getDropLocationId());
        order.setStatus(OrderStatus.CREATED);
        order.setPriority(
                request.getPriority() != null
                        ? request.getPriority()
                        : OrderPriority.STANDARD
        );
        order.setCreatedAt(LocalDateTime.now());

          OrderEntity saved = orderRepository.save(order);

        return toDTO(saved);
    }

    @Transactional
    public Order updateStatus(Long orderId, OrderStatus status) {

        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() ->
                        new RuntimeException("Order not found: " + orderId));

        order.setStatus(status);

        if (status == OrderStatus.PICKED_UP) {
            order.setPickupTime(LocalDateTime.now());
        }

        if (status == OrderStatus.DELIVERED) {
            order.setDeliveryTime(LocalDateTime.now());
        }

        OrderEntity saved = orderRepository.save(order);

        if (status == OrderStatus.DELIVERED && saved.getRiderId() != null) {
            // hubAllocationService.allocateHub(saved.getRiderId());
        }

        return toDTO(saved);
    }

    private Order toDTO(OrderEntity order) {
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

    @Transactional
    public Order handleBreakdown(Long orderId, Long riderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new RuntimeException("Order not found: " + orderId));

        RiderEntity oldRider = riderRepository.findById(riderId)
                .orElseThrow(() -> new RuntimeException("Rider not found: " + riderId));

        VehicleEntity oldVehicle = vehicleRepository.findById(oldRider.getVehicleId())
                .orElseThrow(() -> new RuntimeException("Vehicle not found: " + oldRider.getVehicleId()));

        // Mark old rider and vehicle as out of service
        oldRider.setStatus(RiderStatus.OFFLINE);
        riderRepository.save(oldRider);

        oldVehicle.setStatus(VehicleStatus.MAINTENANCE);
        vehicleRepository.save(oldVehicle);

        // Determine pickup location and new order status based on current status
        Long pickupLocationId;

        if (order.getStatus() == OrderStatus.RIDER_EN_ROUTE_PICKUP || order.getStatus() == OrderStatus.ASSIGNED) {
            // Breakdown before pickup - use original pickup location, reset to CREATED
            PickupPointEntity pickupPoint = pickupPointRepository.findById(order.getPickupId())
                    .orElseThrow(() -> new RuntimeException("PickupPoint not found: " + order.getPickupId()));
            pickupLocationId = pickupPoint.getLocationId();
            order.setStatus(OrderStatus.CREATED);
        } else if (order.getStatus() == OrderStatus.OUT_FOR_DELIVERY) {
            // Breakdown after pickup - new rider picks from rider's current location
            pickupLocationId = oldRider.getCurrentLocationId();
            order.setStatus(OrderStatus.ASSIGNED);
        } else {
            throw new RuntimeException("Cannot handle breakdown for order in status: " + order.getStatus());
        }

        order.setRiderId(null);
        orderRepository.save(order);

        // Re-allocate with the appropriate pickup location
        RiderService riderService = riderServiceFactory.getRiderService(order.getPriority());
        return riderService.allocateRider(orderId, pickupLocationId);
    }
}