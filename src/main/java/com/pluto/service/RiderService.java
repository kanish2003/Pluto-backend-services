package com.pluto.service;

import com.pluto.dto.Order;

public interface RiderService {
    Order allocateRider(Long orderId, Long pickupLocationId);
}