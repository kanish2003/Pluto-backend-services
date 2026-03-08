package com.pluto.dto;

import com.pluto.enums.OrderStatus;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Order {

    private Long id;
    private Long riderId;
    private Long clientId;
    private Long pickupId;
    private Long dropLocationId;
    private OrderStatus status;
    private OrderPriority priority;
    private LocalDateTime createdAt;
    private LocalDateTime pickupTime;
    private LocalDateTime deliveryTime;
}