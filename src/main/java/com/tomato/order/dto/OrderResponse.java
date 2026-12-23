package com.tomato.order.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        String status,
        String paymentStatus,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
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
        List<ItemResponse> items) {

    public record ItemResponse(UUID menuItemId, String name, int quantity, BigDecimal unitPrice, BigDecimal lineTotal) {
    }
}
