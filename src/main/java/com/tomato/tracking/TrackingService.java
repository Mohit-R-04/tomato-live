package com.tomato.tracking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.Role;
import com.tomato.common.exception.ApiException;
import com.tomato.common.security.AuthPrincipal;
import com.tomato.config.TomatoProperties;
import com.tomato.customer.CustomerService;
import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderStatus;
import com.tomato.order.OrderView;
import com.tomato.rider.RiderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SSE fan-out hub, one channel per order.
 *
 *  - subscribe()     verifies ownership, registers the emitter and immediately sends a
 *                    full "snapshot" event so a client never needs to poll to catch up.
 *                    Reconnecting clients get the same snapshot (Last-Event-ID is
 *                    accepted as a hint; state is always re-sent in full).
 *  - broadcastState() reactively pushes "status"/"eta" whenever the order changes.
 *  - broadcastLocation() pushes "location"/"eta" on rider pings, throttled per order.
 *  - Heartbeats keep proxies from closing idle connections; dead emitters are evicted.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderQueryPort orderPort;
    private final EtaService etaService;
    private final RiderService riderService;
    private final CustomerService customerService;
    private final TomatoProperties properties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final ConcurrentHashMap<UUID, Channel> channels = new ConcurrentHashMap<>();

    public TrackingService(OrderQueryPort orderPort, EtaService etaService, RiderService riderService,
                           CustomerService customerService, TomatoProperties properties, ObjectMapper objectMapper,
                           PlatformTransactionManager transactionManager) {
        this.orderPort = orderPort;
        this.etaService = etaService;
        this.riderService = riderService;
        this.customerService = customerService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    private static final class Channel {
        final java.util.Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
        final AtomicLong sequence = new AtomicLong();
        final AtomicLong lastLocationAt = new AtomicLong();
    }

    public SseEmitter subscribe(UUID orderId, AuthPrincipal principal, String lastEventId) {
        OrderView view = orderPort.getView(orderId);
        boolean allowed = principal.role() == Role.ADMIN
                || (principal.role() == Role.CUSTOMER && customerService.isOwner(view.customerId(), principal.userId()));
        if (!allowed) {
            throw ApiException.forbidden("Only the customer who placed this order can track it");
        }

        SseEmitter emitter = new SseEmitter(properties.tracking().emitterTimeoutMs());
        Channel channel = channels.computeIfAbsent(orderId, id -> new Channel());
        channel.emitters.add(emitter);
        emitter.onCompletion(() -> removeEmitter(orderId, emitter));
        emitter.onTimeout(() -> {
            removeEmitter(orderId, emitter);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // already closed
            }
        });
        emitter.onError(error -> removeEmitter(orderId, emitter));

        try {
            send(channel, emitter, "snapshot", statePayload(view, "snapshot"));
            if (view.status().isTerminal()) {
                removeEmitter(orderId, emitter);
                emitter.complete();
            }
        } catch (Exception ex) {
            removeEmitter(orderId, emitter);
            log.debug("SSE snapshot failed for order {}: {}", orderId, ex.getMessage());
        }
        return emitter;
    }

    /** Called by outbox consumer whenever an order's state changed. */
    public void broadcastState(UUID orderId) {
        Channel channel = channels.get(orderId);
        if (channel == null || channel.emitters.isEmpty()) {
            return;
        }
        OrderView view = orderPort.findView(orderId).orElse(null);
        if (view == null) {
            return;
        }
        Map<String, Object> payload = statePayload(view, "status");
        for (SseEmitter emitter : List.copyOf(channel.emitters)) {
            try {
                send(channel, emitter, "status", payload);
            } catch (Exception ex) {
                removeEmitter(orderId, emitter);
            }
        }
        if (view.status().isTerminal()) {
            for (SseEmitter emitter : List.copyOf(channel.emitters)) {
                removeEmitter(orderId, emitter);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    // already closed
                }
            }
            channels.remove(orderId);
        }
    }

    /** Called for every rider ping. Pushes location + ETA to subscribers of that rider's active orders. */
    public void broadcastLocation(UUID riderId, double lat, double lng, Instant at) {
        if (channels.isEmpty()) {
            return;
        }
        List<OrderView> activeOrders = orderPort.activeByRider(riderId);
        for (OrderView order : activeOrders) {
            Channel channel = channels.get(order.id());
            if (channel == null || channel.emitters.isEmpty()) {
                continue;
            }
            long now = System.currentTimeMillis();
            long previous = channel.lastLocationAt.get();
            if (now - previous < properties.tracking().locationBroadcastMinIntervalMs()) {
                continue;
            }
            if (!channel.lastLocationAt.compareAndSet(previous, now)) {
                continue;
            }
            double distance = EtaCalculator.distanceMeters(lat, lng, order.deliveryLat(), order.deliveryLng());
            int buffer = order.status() == OrderStatus.READY ? properties.tracking().pickupBufferSeconds() : 0;
            int etaSeconds = EtaCalculator.etaSeconds(distance, properties.tracking().etaSpeedMps(), buffer);
            double speed = properties.tracking().etaSpeedMps();

            Map<String, Object> locationPayload = base("location", order.id());
            locationPayload.put("rider_id", riderId);
            locationPayload.put("lat", lat);
            locationPayload.put("lng", lng);
            locationPayload.put("at", at.toString());
            locationPayload.put("distance_remaining_meters", Math.round(distance));
            locationPayload.put("eta_seconds", etaSeconds);

            Map<String, Object> etaPayload = base("eta", order.id());
            etaPayload.put("eta_seconds", etaSeconds);
            etaPayload.put("distance_remaining_meters", Math.round(distance));
            etaPayload.put("method", "straight_line_distance/assumed_speed");
            etaPayload.put("assumed_speed_mps", speed);

            for (SseEmitter emitter : List.copyOf(channel.emitters)) {
                try {
                    send(channel, emitter, "location", locationPayload);
                    send(channel, emitter, "eta", etaPayload);
                } catch (Exception ex) {
                    removeEmitter(order.id(), emitter);
                }
            }
            persistEta(order.id(), etaSeconds);
        }
    }

    /** Keeps idle SSE connections alive through proxies/load balancers; evicts dead emitters. */
    public void sendHeartbeats() {
        for (Map.Entry<UUID, Channel> entry : channels.entrySet()) {
            Channel channel = entry.getValue();
            for (SseEmitter emitter : List.copyOf(channel.emitters)) {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (Exception ex) {
                    removeEmitter(entry.getKey(), emitter);
                }
            }
        }
    }

    public int subscriberCount(UUID orderId) {
        Channel channel = channels.get(orderId);
        return channel == null ? 0 : channel.emitters.size();
    }

    private void persistEta(UUID orderId, int etaSeconds) {
        try {
            txTemplate.executeWithoutResult(status -> orderPort.updateEta(orderId, etaSeconds));
        } catch (Exception ex) {
            log.debug("could not persist eta for order {}: {}", orderId, ex.getMessage());
        }
    }

    private Map<String, Object> statePayload(OrderView view, String type) {
        EtaResult eta = etaService.compute(view);
        Map<String, Object> payload = base(type, view.id());
        payload.put("status", view.status().name());
        payload.put("payment_status", view.paymentStatus().name());
        payload.put("restaurant_id", view.restaurantId());
        payload.put("rider_id", view.riderId());
        payload.put("eta_seconds", eta.etaSeconds());
        payload.put("eta_method", eta.method());
        payload.put("eta_note", eta.note());
        payload.put("distance_meters", eta.distanceMeters() == null ? null : Math.round(eta.distanceMeters()));
        payload.put("delay_reason", view.delayReason());
        if (eta.riderLat() != null) {
            Map<String, Object> riderLocation = new LinkedHashMap<>();
            riderLocation.put("lat", eta.riderLat());
            riderLocation.put("lng", eta.riderLng());
            riderLocation.put("updated_at", eta.riderLocationAt() == null ? null : eta.riderLocationAt().toString());
            payload.put("rider_location", riderLocation);
        }
        payload.put("placed_at", view.placedAt() == null ? null : view.placedAt().toString());
        payload.put("accepted_at", view.acceptedAt() == null ? null : view.acceptedAt().toString());
        payload.put("ready_at", view.readyAt() == null ? null : view.readyAt().toString());
        payload.put("picked_up_at", view.pickedUpAt() == null ? null : view.pickedUpAt().toString());
        payload.put("delivered_at", view.deliveredAt() == null ? null : view.deliveredAt().toString());
        return payload;
    }

    private Map<String, Object> base(String type, UUID orderId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("order_id", orderId);
        payload.put("server_time", OffsetDateTime.now(ZoneOffset.UTC).toString());
        return payload;
    }

    private void send(Channel channel, SseEmitter emitter, String eventName, Map<String, Object> payload) throws IOException {
        String json = toJson(payload);
        long sequence = channel.sequence.incrementAndGet();
        emitter.send(SseEmitter.event()
                .id(String.valueOf(sequence))
                .name(eventName)
                .data(json, MediaType.APPLICATION_JSON));
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize tracking event", e);
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        Channel channel = channels.get(orderId);
        if (channel != null) {
            channel.emitters.remove(emitter);
            if (channel.emitters.isEmpty()) {
                channels.remove(orderId, channel);
            }
        }
    }
}
