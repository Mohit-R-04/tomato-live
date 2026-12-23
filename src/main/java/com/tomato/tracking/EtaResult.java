package com.tomato.tracking;

import java.time.Instant;

/** Result of an ETA computation. All values are straight-line estimates unless noted. */
public record EtaResult(
        Integer etaSeconds,
        Double distanceMeters,
        String method,
        Double riderLat,
        Double riderLng,
        Instant riderLocationAt,
        String riderId,
        String note) {
}
