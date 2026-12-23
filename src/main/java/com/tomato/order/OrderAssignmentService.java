package com.tomato.order;

import com.tomato.common.exception.ApiException;
import com.tomato.infrastructure.outbox.OutboxService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Implements the order module's public port: read models and the state mutations other
 * modules are allowed to trigger (rider assignment, payment settlement, ETA updates).
 * Deliberately a separate bean from OrderService so dispatch can depend on it without a
 * circular dependency.
 */
@Service
public class OrderAssignmentService implements OrderQueryPort {

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OutboxService outboxService;

    public OrderAssignmentService(OrderRepository orderRepository, OrderItemRepository orderItemRepository,
                                  OutboxService outboxService) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.outboxService = outboxService;
    }

    @Override
    @Transactional(readOnly = true)
    public OrderView getView(UUID orderId) {
        return findView(orderId).orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<OrderView> findView(UUID orderId) {
        return orderRepository.findById(orderId).map(this::toView);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderView> listByRestaurant(UUID restaurantId, OrderStatus status) {
        List<Order> orders = status == null
                ? orderRepository.findByRestaurantIdOrderByPlacedAtDesc(restaurantId)
                : orderRepository.findByRestaurantIdAndStatusOrderByPlacedAtDesc(restaurantId, status);
        return toViews(orders);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderView> listByCustomer(UUID customerId) {
        return toViews(orderRepository.findByCustomerIdOrderByPlacedAtDesc(customerId));
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderView> activeByRider(UUID riderId) {
        return toViews(orderRepository.findActiveByRider(riderId));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void assignRider(UUID orderId, UUID riderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        if (order.getStatus() != OrderStatus.READY) {
            throw ApiException.conflict("ORDER_NOT_READY", "Order is not awaiting a rider");
        }
        if (order.getRiderId() != null && !order.getRiderId().equals(riderId)) {
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order already has a different rider");
        }
        order.setRiderId(riderId);
        orderRepository.save(order);
        outboxService.record("ORDER", order.getId(), "ORDER_ASSIGNED",
                payload("order_id", order.getId(), "rider_id", riderId));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseRider(UUID orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getRiderId() == null) {
            return;
        }
        UUID previous = order.getRiderId();
        order.setRiderId(null);
        orderRepository.save(order);
        outboxService.record("ORDER", order.getId(), "ORDER_RIDER_RELEASED",
                payload("order_id", order.getId(), "rider_id", previous));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentResult markPaid(UUID orderId, BigDecimal amount, String providerEventId) {
        Optional<Order> maybeOrder = orderRepository.findByIdForUpdate(orderId);
        if (maybeOrder.isEmpty()) {
            return PaymentResult.ORDER_NOT_PAYABLE;
        }
        Order order = maybeOrder.get();
        if (order.getPaymentStatus() == PaymentStatus.PAID) {
            return PaymentResult.ALREADY_PAID;
        }
        if (order.getStatus() == OrderStatus.CANCELLED || order.getPaymentStatus() == PaymentStatus.FAILED) {
            return PaymentResult.ORDER_NOT_PAYABLE;
        }
        if (order.getTotal().compareTo(amount) != 0) {
            return PaymentResult.AMOUNT_MISMATCH;
        }
        order.setPaymentStatus(PaymentStatus.PAID);
        orderRepository.save(order);
        outboxService.record("ORDER", order.getId(), "PAYMENT_SUCCEEDED",
                payload("order_id", order.getId(), "amount", amount, "provider_event_id", providerEventId));
        return PaymentResult.MARKED_PAID;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void updateEta(UUID orderId, Integer etaSeconds) {
        orderRepository.findById(orderId).ifPresent(order -> {
            if (etaSeconds == null ? order.getEtaSeconds() != null : !etaSeconds.equals(order.getEtaSeconds())) {
                order.setEtaSeconds(etaSeconds);
                orderRepository.save(order);
            }
        });
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void updateDelayReason(UUID orderId, String delayReason) {
        orderRepository.findById(orderId).ifPresent(order -> {
            if (delayReason == null ? order.getDelayReason() != null : !delayReason.equals(order.getDelayReason())) {
                order.setDelayReason(delayReason);
                orderRepository.save(order);
            }
        });
    }

    private List<OrderView> toViews(List<Order> orders) {
        if (orders.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = orders.stream().map(Order::getId).toList();
        Map<UUID, List<OrderItem>> itemsByOrder = new java.util.HashMap<>();
        for (OrderItem item : orderItemRepository.findByOrderIdIn(ids)) {
            itemsByOrder.computeIfAbsent(item.getOrderId(), k -> new ArrayList<>()).add(item);
        }
        return orders.stream()
                .map(o -> toView(o, itemsByOrder.getOrDefault(o.getId(), List.of())))
                .toList();
    }

    public OrderView toView(Order order) {
        return toView(order, orderItemRepository.findByOrderId(order.getId()));
    }

    public OrderView toView(Order order, List<OrderItem> items) {
        List<OrderView.ItemView> itemViews = items.stream()
                .map(i -> new OrderView.ItemView(i.getMenuItemId(), i.getName(), i.getQuantity(), i.getUnitPrice(), i.getLineTotal()))
                .toList();
        return new OrderView(order.getId(), order.getCustomerId(), order.getRestaurantId(), order.getRiderId(),
                order.getStatus(), order.getPaymentStatus(), order.getSubtotal(), order.getDeliveryFee(), order.getTotal(),
                order.getCurrency(), order.getDeliveryLat(), order.getDeliveryLng(), order.getNotes(), order.getEtaSeconds(),
                order.getDelayReason(), order.getCancelReason(), order.getPlacedAt(), order.getAcceptedAt(), order.getReadyAt(),
                order.getPickedUpAt(), order.getDeliveredAt(), order.getCancelledAt(), itemViews);
    }

    static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
