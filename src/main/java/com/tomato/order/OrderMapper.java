package com.tomato.order;

import com.tomato.order.dto.OrderResponse;

import java.util.List;

public final class OrderMapper {

    private OrderMapper() {
    }

    public static OrderResponse toResponse(OrderView view) {
        List<OrderResponse.ItemResponse> items = view.items() == null ? List.of() : view.items().stream()
                .map(i -> new OrderResponse.ItemResponse(i.menuItemId(), i.name(), i.quantity(), i.unitPrice(), i.lineTotal()))
                .toList();
        return new OrderResponse(
                view.id(), view.status().name(), view.paymentStatus().name(),
                view.customerId(), view.restaurantId(), view.riderId(),
                view.subtotal(), view.deliveryFee(), view.total(), view.currency(),
                view.deliveryLat(), view.deliveryLng(), view.notes(),
                view.etaSeconds(), view.delayReason(), view.cancelReason(),
                view.placedAt(), view.acceptedAt(), view.readyAt(), view.pickedUpAt(),
                view.deliveredAt(), view.cancelledAt(), items);
    }
}
