package com.tripengine.integration.geocoding;

import com.tripengine.domain.model.GeoPoint;

public interface GeocodingClient {
    GeocodedLocation geocode(String destination);

    record GeocodedLocation(String displayName, GeoPoint center, double regionRadiusKm) {
        public GeocodedLocation(String displayName, GeoPoint center) {
            this(displayName, center, 15.0);
        }
    }
}
