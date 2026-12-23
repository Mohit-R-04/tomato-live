package com.tomato.tracking;

import com.tomato.common.util.GeoUtils;

/**
 * Straight-line ETA: great-circle distance / average speed + buffer. This is deliberately
 * NOT presented as road routing — there is no routing provider. Callers surface the
 * {@code method} string alongside the number so clients know what they are looking at.
 */
public final class EtaCalculator {

    private static final int MIN_ETA_SECONDS = 60;

    private EtaCalculator() {
    }

    public static double distanceMeters(double fromLat, double fromLng, double toLat, double toLng) {
        return GeoUtils.haversineMeters(fromLat, fromLng, toLat, toLng);
    }

    public static int etaSeconds(double distanceMeters, double speedMps, int bufferSeconds) {
        double seconds = distanceMeters / speedMps + bufferSeconds;
        return (int) Math.max(MIN_ETA_SECONDS, Math.round(seconds));
    }
}
