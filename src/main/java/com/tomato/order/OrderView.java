package com.tomato.order;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Read model shared across modules so no other module touches the orders tables directly. */
public record OrderView(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        BigDecimal subtotal,
        BigDecimal deliveryFee,
        BigDecimal total,
        String currency,
        double deliveryLat,
        double deliveryLng,
        String notes,
        Integer etaSeconds,
        String delayReason,
        String cancelReason,
        OffsetDateTime placedAt,
        OffsetDateTime acceptedAt,
        OffsetDateTime readyAt,
        OffsetDateTime pickedUpAt,
        OffsetDateTime deliveredAt,
        OffsetDateTime cancelledAt,
        List<ItemView> items) {

    public record ItemView(UUID menuItemId, String name, int quantity, BigDecimal unitPrice, BigDecimal lineTotal) {
    }
}
