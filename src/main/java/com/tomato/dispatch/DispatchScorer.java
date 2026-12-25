package com.tomato.dispatch;

/**
 * Pure scoring rules for the two dispatch bonuses. Kept free of Spring/JPA so the math is
 * unit-tested directly.
 *
 * <ul>
 *   <li><b>Surge-aware assignment.</b> A pickup zone is a ~1.1 km grid cell. Its surge factor is
 *       {@code waiting READY orders ÷ free riders in the cell}, clamped to {@code [1, max]}.
 *       While surging, the search radius is widened (up to 2×) and riders already inside the
 *       zone are preferred (their distance is divided by the factor).</li>
 *   <li><b>Route batching.</b> A rider who already holds exactly one active assignment and still
 *       has spare capacity can take a second order on the same route when it is close to their
 *       current position: its score is multiplied by {@code batchBonus} (&lt; 1), so a nearby
 *       batching rider is tried before an idle rider who is farther away.</li>
 * </ul>
 */
public final class DispatchScorer {

    private DispatchScorer() {
    }

    /** Surge factor from demand (waiting orders) and supply (free riders in the zone). */
    public static double surgeMultiplier(int waitingOrders, int freeRidersInZone, double maxMultiplier) {
        if (waitingOrders <= 0) {
            return 1.0;
        }
        if (waitingOrders <= 1 && freeRidersInZone >= 1) {
            return 1.0;
        }
        double ratio = (double) waitingOrders / Math.max(1, freeRidersInZone);
        double clamped = Math.max(1.0, Math.min(maxMultiplier, ratio));
        return Math.round(clamped * 100.0) / 100.0;
    }

    /** Widened search radius during surge: grows with the factor's excess, capped at 2× the base. */
    public static double widenedRadiusKm(double baseRadiusKm, double surgeMultiplier) {
        if (surgeMultiplier <= 1.0) {
            return baseRadiusKm;
        }
        double growth = Math.min(1.0, (surgeMultiplier - 1.0) / 2.0);
        return baseRadiusKm * (1.0 + growth);
    }

    /** Lower score = tried first. */
    public static double score(double distanceMeters, boolean insideSurgeZone, double surgeMultiplier,
                               boolean batchEligible, double batchBonus) {
        double score = distanceMeters;
        if (surgeMultiplier > 1.0 && insideSurgeZone) {
            score = score / surgeMultiplier;
        }
        if (batchEligible) {
            score = score * batchBonus;
        }
        return score;
    }
}
