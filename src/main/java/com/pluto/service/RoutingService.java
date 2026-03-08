package com.pluto.service;

import com.pluto.entity.LocationEntity;


public interface RoutingService {
    double getEta(LocationEntity from, LocationEntity to);
    double getDistance(LocationEntity from, LocationEntity to);
}