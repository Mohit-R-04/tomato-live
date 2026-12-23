package com.tomato.order;

import java.util.UUID;

/**
 * Commands the order module sends to the dispatch module. Implemented by the dispatch
 * service; all three join the caller's transaction so the order state change and the
 * queue/outbox rows commit atomically.
 */
public interface DispatchPort {

    /** Called when an order transitions to READY. Enqueues a dispatch job (idempotently). */
    void enqueueForReadyOrder(UUID orderId);

    /** Called when an order is cancelled: releases offers/reservations and closes the job. */
    void cancelForOrder(UUID orderId);

    /** Called when an order is delivered: fulfils the live reservation and completes the assignment. */
    void completeForOrder(UUID orderId);
}
