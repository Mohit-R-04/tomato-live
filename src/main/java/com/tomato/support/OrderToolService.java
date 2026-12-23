package com.tomato.support;

import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderView;
import com.tomato.tracking.EtaResult;
import com.tomato.tracking.EtaService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The four backend tools exposed to the LLM. Every value comes from the order store, the
 * live location store or the ETA calculator. Nothing is synthesized.
 */
@Service
public class OrderToolService {

    private final OrderQueryPort orderPort;
    private final EtaService etaService;
    private final DelayClassifier delayClassifier;

    public OrderToolService(OrderQueryPort orderPort, EtaService etaService, DelayClassifier delayClassifier) {
        this.orderPort = orderPort;
        this.etaService = etaService;
        this.delayClassifier = delayClassifier;
    }

    public Map<String, Object> getOrderDetails(UUID orderId) {
        OrderView o = orderPort.getView(orderId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", o.id());
        result.put("status", o.status().name());
        result.put("payment_status", o.paymentStatus().name());
        result.put("restaurant_id", o.restaurantId());
        result.put("rider_id", o.riderId());
        result.put("total", o.total());
        result.put("currency", o.currency());
        result.put("placed_at", str(o.placedAt()));
        result.put("accepted_at", str(o.acceptedAt()));
        result.put("ready_at", str(o.readyAt()));
        result.put("picked_up_at", str(o.pickedUpAt()));
        result.put("delivered_at", str(o.deliveredAt()));
        result.put("cancelled_at", str(o.cancelledAt()));
        result.put("cancel_reason", o.cancelReason());
        result.put("eta_seconds", o.etaSeconds());
        result.put("recorded_delay_reason", o.delayReason());
        List<Map<String, Object>> items = new ArrayList<>();
        for (OrderView.ItemView item : o.items()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", item.name());
            row.put("quantity", item.quantity());
            row.put("unit_price", item.unitPrice());
            items.add(row);
        }
        result.put("items", items);
        return result;
    }

    public Map<String, Object> getRiderLocation(UUID orderId) {
        OrderView o = orderPort.getView(orderId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", o.id());
        if (o.riderId() == null) {
            result.put("available", false);
            result.put("reason", "No rider is assigned to this order yet");
            return result;
        }
        result.put("rider_id", o.riderId());
        EtaResult eta = etaService.compute(o);
        result.put("available", eta.riderLat() != null);
        if (eta.riderLat() != null) {
            result.put("lat", eta.riderLat());
            result.put("lng", eta.riderLng());
            result.put("updated_at", eta.riderLocationAt() == null ? null : eta.riderLocationAt().toString());
        } else {
            result.put("reason", "Rider is assigned but has not reported a location yet");
        }
        return result;
    }

    public Map<String, Object> calculateETA(UUID orderId) {
        OrderView o = orderPort.getView(orderId);
        EtaResult eta = etaService.compute(o);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", o.id());
        result.put("eta_seconds", eta.etaSeconds());
        result.put("distance_meters", eta.distanceMeters() == null ? null : Math.round(eta.distanceMeters()));
        result.put("method", eta.method());
        result.put("note", eta.note());
        return result;
    }

    public Map<String, Object> getDelayReason(UUID orderId) {
        OrderView o = orderPort.getView(orderId);
        DelayClassifier.Assessment assessment = delayClassifier.classify(o, Instant.now());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", o.id());
        result.put("delay_reason", assessment.reason().name());
        result.put("explanation", assessment.explanation());
        return result;
    }

    private String str(java.time.OffsetDateTime value) {
        return value == null ? null : value.toString();
    }
}
