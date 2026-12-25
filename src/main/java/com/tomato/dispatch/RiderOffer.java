package com.tomato.dispatch;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "rider_offers")
@Getter
@Setter
@NoArgsConstructor
public class RiderOffer {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Column(name = "reservation_id", nullable = false)
    private UUID reservationId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OfferStatus status;

    @Column(name = "expires_at", nullable = false)
    private OffsetDateTime expiresAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "responded_at")
    private OffsetDateTime respondedAt;

    /** Set when this offer batches the order onto a rider who already has this active order. */
    @Column(name = "batch_with_order_id")
    private UUID batchWithOrderId;

    /** Surge factor of the pickup zone when the offer was created (1.00 = normal). */
    @Column(name = "surge_multiplier", precision = 4, scale = 2)
    private java.math.BigDecimal surgeMultiplier;
}
