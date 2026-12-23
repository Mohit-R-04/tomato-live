package com.tomato.rider;

import java.util.UUID;

/** A rider that was found near a point, already sorted nearest-first by Redis GEOSEARCH. */
public record RiderCandidate(UUID riderId, double lat, double lng, double distanceMeters) {
}
