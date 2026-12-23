package com.tomato.order;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderStatusTest {

    @Test
    void happyPathTransitionsAreLegal() {
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.ACCEPTED)).isTrue();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.READY)).isTrue();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.PICKED_UP)).isTrue();
        assertThat(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.DELIVERED)).isTrue();
    }

    @Test
    void skippingStatesIsIllegal() {
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.READY)).isFalse();
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.PICKED_UP)).isFalse();
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.DELIVERED)).isFalse();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.PICKED_UP)).isFalse();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.DELIVERED)).isFalse();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.DELIVERED)).isFalse();
    }

    @Test
    void backwardsTransitionsAreIllegal() {
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.PLACED)).isFalse();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.ACCEPTED)).isFalse();
        assertThat(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.READY)).isFalse();
        assertThat(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.PICKED_UP)).isFalse();
    }

    @Test
    void cancellationOnlyBeforePickup() {
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.CANCELLED)).isFalse();
        assertThat(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.CANCELLED)).isFalse();
    }

    @Test
    void terminalStatesAcceptNothing() {
        assertThat(OrderStatus.DELIVERED.allowedNext()).isEmpty();
        assertThat(OrderStatus.CANCELLED.allowedNext()).isEmpty();
        assertThat(OrderStatus.DELIVERED.isTerminal()).isTrue();
        assertThat(OrderStatus.CANCELLED.isTerminal()).isTrue();
        assertThat(OrderStatus.READY.isTerminal()).isFalse();
    }
}
