package com.pluto.dto;

import com.pluto.enums.OrderPriority;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class OrderRequest {

    private Long clientId;
    private Long pickupId;
    private Long dropLocationId;
    private OrderPriority priority;
}