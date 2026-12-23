package com.tomato.order;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public read/lifecycle API of the order module. Other modules depend on this port,
 * never on OrderRepository or the Order entity.
 *
 * The mutating methods are meant to be invoked inside the caller's transaction
 * (they join it via REQUIRED propagation).
 */
public interface OrderQueryPort {

    OrderView getView(UUID orderId);

    Optional<OrderView> findView(UUID orderId);

    List<OrderView> listByRestaurant(UUID restaurantId, OrderStatus status);

    List<OrderView> listByCustomer(UUID customerId);

    List<OrderView> activeByRider(UUID riderId);

    /** Sets the rider while the order waits in READY. Fails if the order is not READY or already has a rider. */
    void assignRider(UUID orderId, UUID riderId);

    /** Clears the rider when an order is cancelled after assignment. */
    void releaseRider(UUID orderId);

    /** Marks the order paid after a verified webhook; validates the amount and is idempotent. */
    PaymentResult markPaid(UUID orderId, BigDecimal amount, String providerEventId);

    void updateEta(UUID orderId, Integer etaSeconds);

    void updateDelayReason(UUID orderId, String delayReason);

    enum PaymentResult {
        MARKED_PAID,
        ALREADY_PAID,
        AMOUNT_MISMATCH,
        ORDER_NOT_PAYABLE
    }
}
