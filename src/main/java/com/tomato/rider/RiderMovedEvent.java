package com.tomato.rider;

import java.time.Instant;
import java.util.UUID;

/** Published after a rider ping is stored. Consumed by tracking to push live positions. */
public record RiderMovedEvent(UUID riderId, double lat, double lng, Instant at) {
}
