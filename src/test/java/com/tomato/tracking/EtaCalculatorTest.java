package com.tomato.tracking;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class EtaCalculatorTest {

    @Test
    void distanceBetweenSamePointIsZero() {
        assertThat(EtaCalculator.distanceMeters(13.0827, 80.2707, 13.0827, 80.2707)).isZero();
    }

    @Test
    void distanceMatchesHaversineForShortHop() {
        // ~0.0073 degrees of latitude is about 811 m
        double meters = EtaCalculator.distanceMeters(13.0827, 80.2707, 13.0900, 80.2707);
        assertThat(meters).isCloseTo(811, within(15.0));
    }

    @Test
    void etaIsDistanceOverSpeedPlusBuffer() {
        // 1300 m at 6.5 m/s = 200 s, + 120 s buffer = 320 s
        assertThat(EtaCalculator.etaSeconds(1300, 6.5, 120)).isEqualTo(320);
    }

    @Test
    void etaHasAFloorSoImmediateDropoffIsNotZero() {
        assertThat(EtaCalculator.etaSeconds(0, 6.5, 0)).isEqualTo(60);
        assertThat(EtaCalculator.etaSeconds(10, 6.5, 0)).isEqualTo(60);
    }

    @Test
    void etaGrowsLinearlyWithDistance() {
        int near = EtaCalculator.etaSeconds(1000, 5.0, 0);
        int far = EtaCalculator.etaSeconds(2000, 5.0, 0);
        assertThat(near).isEqualTo(200);
        assertThat(far).isEqualTo(400);
    }
}
