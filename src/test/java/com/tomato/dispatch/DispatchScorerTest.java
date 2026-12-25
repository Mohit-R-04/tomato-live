package com.tomato.dispatch;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DispatchScorerTest {

    @Test
    void surgeMultiplierIsDemandOverSupplyClampedToRange() {
        assertThat(DispatchScorer.surgeMultiplier(1, 1, 3.0)).isEqualTo(1.0);   // one order, one rider: no surge
        assertThat(DispatchScorer.surgeMultiplier(1, 5, 3.0)).isEqualTo(1.0);   // plenty of supply
        assertThat(DispatchScorer.surgeMultiplier(2, 1, 3.0)).isEqualTo(2.0);   // 2 waiting, 1 free rider
        assertThat(DispatchScorer.surgeMultiplier(3, 2, 3.0)).isEqualTo(1.5);
        assertThat(DispatchScorer.surgeMultiplier(10, 1, 3.0)).isEqualTo(3.0);  // clamped at max
        assertThat(DispatchScorer.surgeMultiplier(5, 0, 3.0)).isEqualTo(3.0);   // no supply at all -> max surge
        assertThat(DispatchScorer.surgeMultiplier(0, 4, 3.0)).isEqualTo(1.0);
    }

    @Test
    void searchRadiusWidensDuringSurgeUpToTwiceTheBase() {
        assertThat(DispatchScorer.widenedRadiusKm(3.0, 1.0)).isEqualTo(3.0);
        assertThat(DispatchScorer.widenedRadiusKm(3.0, 2.0)).isEqualTo(4.5);
        assertThat(DispatchScorer.widenedRadiusKm(3.0, 3.0)).isEqualTo(6.0);
        assertThat(DispatchScorer.widenedRadiusKm(3.0, 9.0)).isEqualTo(6.0);   // never beyond 2x base
    }

    @Test
    void batchingRiderIsPreferredOverAFartherIdleRider() {
        // idle rider 400 m away vs batch-eligible rider 600 m away with batchBonus 0.5 -> 300
        double idle = DispatchScorer.score(400, false, 1.0, false, 0.5);
        double batch = DispatchScorer.score(600, false, 1.0, true, 0.5);
        assertThat(batch).isLessThan(idle);
        // but a batching rider far away (3 km -> 1.5 km equivalent) loses to a close idle rider
        double farBatch = DispatchScorer.score(3000, false, 1.0, true, 0.5);
        assertThat(farBatch).isGreaterThan(idle);
    }

    @Test
    void duringSurgeRidersInsideTheZoneArePreferred() {
        double inside = DispatchScorer.score(900, true, 3.0, false, 0.5);   // 300
        double outside = DispatchScorer.score(1200, false, 3.0, false, 0.5); // 1200
        assertThat(inside).isLessThan(outside);
        // outside the surge zone the distance is not discounted
        assertThat(DispatchScorer.score(1200, false, 3.0, false, 0.5)).isEqualTo(1200.0);
        // surge and batching bonuses compose
        assertThat(DispatchScorer.score(900, true, 3.0, true, 0.5)).isEqualTo(150.0);
    }
}
