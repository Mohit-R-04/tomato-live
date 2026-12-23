package com.tomato.tracking;

import com.tomato.infrastructure.outbox.OutboxEventPublished;
import com.tomato.rider.RiderMovedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Bridges domain events to the SSE hub:
 *  - outbox events for an ORDER trigger a status/ETA push
 *  - rider location pings trigger location/ETA pushes to that rider's active orders
 */
@Component
public class TrackingEventListeners {

    private static final Set<String> CUSTOMER_VISIBLE_EVENTS = Set.of(
            "ORDER_STATUS_CHANGED", "ORDER_ASSIGNED", "ORDER_RIDER_RELEASED", "PAYMENT_SUCCEEDED",
            "DISPATCH_CANCELLED", "OFFER_ACCEPTED");

    private final TrackingService trackingService;

    public TrackingEventListeners(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @EventListener
    public void onOutboxEvent(OutboxEventPublished event) {
        if ("ORDER".equals(event.aggregateType()) && CUSTOMER_VISIBLE_EVENTS.contains(event.eventType())) {
            trackingService.broadcastState(event.aggregateId());
        }
    }

    @EventListener
    public void onRiderMoved(RiderMovedEvent event) {
        trackingService.broadcastLocation(event.riderId(), event.lat(), event.lng(), event.at());
    }

    @Scheduled(fixedDelayString = "${tomato.tracking.heartbeat-interval-ms:15000}")
    public void heartbeats() {
        trackingService.sendHeartbeats();
    }
}
