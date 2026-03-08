package com.pluto.service;

import com.pluto.enums.OrderPriority;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RiderServiceFactory
{
    @Qualifier("standardRiderService")
    private final RiderService standardRiderService;

    @Qualifier("quickCommerceRiderService")
    private final RiderService quickCommerceRiderService;

    public RiderService getRiderService(OrderPriority priority) {
        if (OrderPriority.EXPRESS == priority) {
            return quickCommerceRiderService;
        } else {
            return standardRiderService;
        }
    }
}