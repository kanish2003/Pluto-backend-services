package com.pluto.controller;

import com.pluto.dto.Order;
import com.pluto.dto.OrderRequest;
import com.pluto.entity.OrderEntity;
import com.pluto.entity.PickupPointEntity;
import com.pluto.enums.OrderStatus;
import com.pluto.service.OrderService;
import com.pluto.service.RiderService;
import com.pluto.service.RiderServiceFactory;
import com.pluto.repository.OrderRepository;
import com.pluto.repository.PickupPointRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class Controller {

    private final OrderService orderService;
    private final RiderServiceFactory riderServiceFactory;
    private final OrderRepository orderRepository;
    private final PickupPointRepository pickupPointRepository;

    @PostMapping("/orders")
    public ResponseEntity<Order> createOrder(@RequestBody OrderRequest request) {
        Order response = orderService.createOrder(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/rider-allocation/{orderId}")
    public ResponseEntity<Order> allocateRider(@PathVariable Long orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new RuntimeException("Order not found: " + orderId));

        PickupPointEntity pickupPoint = pickupPointRepository.findById(order.getPickupId())
                .orElseThrow(() -> new RuntimeException("PickupPoint not found: " + order.getPickupId()));

        RiderService riderService = riderServiceFactory.getRiderService(order.getPriority());
        Order result = riderService.allocateRider(orderId, pickupPoint.getLocationId());

        return ResponseEntity.ok(result);
    }

    @PostMapping("/vehicle-breakdown")
    public ResponseEntity<Order> handleBreakdown(@RequestParam Long orderId, @RequestParam Long riderId) {
        Order result = orderService.handleBreakdown(orderId, riderId);
        return ResponseEntity.ok(result);
    }

    @PatchMapping("/orders/{id}/status")
    public ResponseEntity<Order> updateOrderStatus(@PathVariable Long id, @RequestParam OrderStatus status) {
        Order result = orderService.updateStatus(id, status);
        return ResponseEntity.ok(result);
    }
}