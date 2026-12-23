package com.tomato.support;

import com.tomato.order.OrderStatus;
import com.tomato.order.OrderView;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * Deterministic, explainable delay classification from real order timestamps.
 * No model is involved, so ops gets reproducible labels; the AI only narrates them.
 */
@Component
public class DelayClassifier {

    public record Assessment(DelayReason reason, String explanation) {
    }

    public Assessment classify(OrderView order, Instant now) {
        if (order.status() == OrderStatus.DELIVERED) {
            return new Assessment(DelayReason.UNKNOWN, "Order was delivered; no delay reason recorded.");
        }
        if (order.status() == OrderStatus.CANCELLED) {
            return new Assessment(DelayReason.UNKNOWN, "Order was cancelled: " + (order.cancelReason() == null ? "no reason given" : order.cancelReason()));
        }

        if (order.paymentStatus() == com.tomato.order.PaymentStatus.PENDING && ageSeconds(order.placedAt(), now) > 60) {
            return new Assessment(DelayReason.PAYMENT_DELAY,
                    "Payment has not been confirmed " + ageSeconds(order.placedAt(), now) + "s after the order was placed.");
        }

        // Kitchen-side checks only apply while the order is still in the restaurant's hands.
        // Once a rider has picked the order up, history is no longer the active delay cause.
        if (order.status() == OrderStatus.PLACED && ageSeconds(order.placedAt(), now) > 120) {
            return new Assessment(DelayReason.RESTAURANT_DELAY,
                    "Restaurant has not accepted the order within 120s of it being placed.");
        }
        if ((order.status() == OrderStatus.ACCEPTED || order.status() == OrderStatus.READY)
                && order.placedAt() != null && order.acceptedAt() != null) {
            long toAccept = Duration.between(order.placedAt(), order.acceptedAt()).getSeconds();
            if (toAccept > 180) {
                return new Assessment(DelayReason.RESTAURANT_DELAY,
                        "Restaurant took " + toAccept + "s to accept the order (threshold 180s).");
            }
        }
        if ((order.status() == OrderStatus.ACCEPTED || order.status() == OrderStatus.READY)
                && order.readyAt() != null && order.acceptedAt() != null) {
            long toReady = Duration.between(order.acceptedAt(), order.readyAt()).getSeconds();
            if (toReady > 30 * 60) {
                return new Assessment(DelayReason.RESTAURANT_DELAY,
                        "Restaurant took " + toReady + "s to mark the order READY after accepting.");
            }
        }

        if (order.status() == OrderStatus.READY && order.riderId() == null && ageSeconds(order.readyAt(), now) > 30) {
            return new Assessment(DelayReason.RIDER_UNAVAILABLE,
                    "No rider has accepted the order " + ageSeconds(order.readyAt(), now) + "s after it became READY.");
        }

        if (order.status() == OrderStatus.PICKED_UP && order.pickedUpAt() != null) {
            long riding = Duration.between(order.pickedUpAt().toInstant(), now).getSeconds();
            int baseline = order.etaSeconds() != null ? order.etaSeconds() : 1800;
            if (riding > baseline + 300) {
                return new Assessment(DelayReason.TRAFFIC_DELAY,
                        "Rider has been on the way for " + riding + "s against an estimated " + baseline + "s (threshold +300s).");
            }
        }
        return new Assessment(DelayReason.UNKNOWN, "No delay condition detected from current order timestamps.");
    }

    private long ageSeconds(OffsetDateTime since, Instant now) {
        if (since == null) {
            return 0;
        }
        return Math.max(0, Duration.between(since.toInstant(), now).getSeconds());
    }
}
