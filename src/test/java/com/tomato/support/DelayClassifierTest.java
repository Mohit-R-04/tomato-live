package com.tomato.support;

import com.tomato.order.OrderStatus;
import com.tomato.order.OrderView;
import com.tomato.order.PaymentStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DelayClassifierTest {

    private final DelayClassifier classifier = new DelayClassifier();
    private final Instant now = Instant.parse("2026-12-23T10:00:00Z");

    private OrderView view(OrderStatus status, PaymentStatus paymentStatus, OffsetDateTime placed,
                           OffsetDateTime accepted, OffsetDateTime ready, OffsetDateTime pickedUp) {
        return new OrderView(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, status, paymentStatus,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, "INR", 13.08, 80.27, null, 600, null, null,
                placed, accepted, ready, pickedUp, null, null, List.of());
    }

    private OffsetDateTime ago(int seconds) {
        return OffsetDateTime.ofInstant(now.minusSeconds(seconds), ZoneOffset.UTC);
    }

    @Test
    void unpaidOrderOlderThanAMinuteIsPaymentDelay() {
        var assessment = classifier.classify(view(OrderStatus.PLACED, PaymentStatus.PENDING, ago(90), null, null, null), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.PAYMENT_DELAY);
    }

    @Test
    void freshUnpaidOrderIsNotYetADelay() {
        var assessment = classifier.classify(view(OrderStatus.PLACED, PaymentStatus.PENDING, ago(10), null, null, null), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.UNKNOWN);
    }

    @Test
    void restaurantNotAcceptingInTwoMinutesIsRestaurantDelay() {
        var assessment = classifier.classify(view(OrderStatus.PLACED, PaymentStatus.PAID, ago(150), null, null, null), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.RESTAURANT_DELAY);
        assertThat(assessment.explanation()).contains("120s");
    }

    @Test
    void slowRestaurantAcceptanceIsRestaurantDelay() {
        var assessment = classifier.classify(view(OrderStatus.ACCEPTED, PaymentStatus.PAID, ago(400), ago(100), null, null), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.RESTAURANT_DELAY);
        assertThat(assessment.explanation()).contains("300s");
    }

    @Test
    void readyOrderWithNoRiderIsRiderUnavailable() {
        var assessment = classifier.classify(view(OrderStatus.READY, PaymentStatus.PAID, ago(600), ago(500), ago(60), null), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.RIDER_UNAVAILABLE);
        assertThat(assessment.explanation()).contains("60s");
    }

    @Test
    void newlyReadyOrderWithNoRiderIsNotYetDelayed() {
        var assessment = classifier.classify(view(OrderStatus.READY, PaymentStatus.PAID, ago(600), ago(500), ago(5), null), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.UNKNOWN);
    }

    @Test
    void riderOnTheWayBeyondBaselineIsTrafficDelay() {
        var assessment = classifier.classify(view(OrderStatus.PICKED_UP, PaymentStatus.PAID, ago(4000), ago(3800), ago(3600), ago(3500)), now);
        assertThat(assessment.reason()).isEqualTo(DelayReason.TRAFFIC_DELAY);
        assertThat(assessment.explanation()).contains("3500s");
    }

    @Test
    void deliveredAndCancelledOrdersAreNotDelayed() {
        assertThat(classifier.classify(view(OrderStatus.DELIVERED, PaymentStatus.PAID, ago(5000), ago(4900), ago(4800), ago(4700)), now).reason())
                .isEqualTo(DelayReason.UNKNOWN);
        assertThat(classifier.classify(view(OrderStatus.CANCELLED, PaymentStatus.PAID, ago(500), null, null, null), now).reason())
                .isEqualTo(DelayReason.UNKNOWN);
    }
}
