package com.pluto.service.impl;

import com.pluto.entity.LocationEntity;
import com.pluto.service.RoutingService;
import org.springframework.stereotype.Service;

import javax.validation.constraints.NotNull;

@Service
public class GoogleMapsRoutingServiceImpl implements RoutingService {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double AVG_SPEED_KMH = 25.0;

    // In production, this would call Google Maps Distance Matrix API:
    // GET https://maps.googleapis.com/maps/api/distancematrix/json
    //          ?origins={from.lat},{from.lng}
    //          &destinations={to.lat},{to.lng}
    //          &key={API_KEY}
    
    // The response gives exact road distance and duration accounting for 
    // real-time traffic. For now, we approximate using Haversine + average
    // city speed to keep service functional without an API key.
    
    // Swapping to real Google Maps requires only changing these two methods -
    // no changes to rider or hub allocation logic.

    @Override
    public double getEta(LocationEntity from, LocationEntity to) {
        double distanceKm = getDistance(from, to);
        return (distanceKm / AVG_SPEED_KMH) * 60; // ETA in minutes
    }

    @Override
    public double getDistance(@NotNull LocationEntity from, @NotNull LocationEntity to) {
        double dLat = Math.toRadians(to.getLat() - from.getLat());
        double dLng = Math.toRadians(to.getLng() - from.getLng());
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                 + Math.cos(Math.toRadians(from.getLat())) * Math.cos(Math.toRadians(to.getLat()))
                 * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        double haversineKm = EARTH_RADIUS_KM * c;
        
        // 1.3x multiplier to approximate road distance vs straight-line
        return haversineKm * 1.3;
    }
}