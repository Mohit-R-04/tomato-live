package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.common.exception.ApiException;
import com.tomato.common.security.AuthPrincipal;
import com.tomato.config.TomatoProperties;
import com.tomato.customer.Customer;
import com.tomato.customer.CustomerService;
import com.tomato.infrastructure.outbox.OutboxService;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.dto.OrderResponse;
import com.tomato.order.dto.UpdateOrderStatusRequest;
import com.tomato.restaurant.MenuItem;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Order lifecycle: idempotent creation, ownership-checked reads and the guarded state
 * machine. Illegal transitions and wrong-actor transitions are rejected here; the
 * database adds its own backstops (active-offer/assignment uniqueness, capacity trigger).
 */
@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final OrderAssignmentService assignmentService;
    private final CustomerService customerService;
    private final RestaurantService restaurantService;
    private final RiderService riderService;
    private final DispatchPort dispatchPort;
    private final OutboxService outboxService;
    private final TomatoProperties properties;
    private final TransactionTemplate transactionTemplate;

    public OrderService(OrderRepository orderRepository, OrderItemRepository orderItemRepository,
                        IdempotencyKeyRepository idempotencyKeyRepository, OrderAssignmentService assignmentService,
                        CustomerService customerService, RestaurantService restaurantService, RiderService riderService,
                        DispatchPort dispatchPort, OutboxService outboxService, TomatoProperties properties,
                        PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.assignmentService = assignmentService;
        this.customerService = customerService;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
        this.dispatchPort = dispatchPort;
        this.outboxService = outboxService;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public record CreateResult(OrderResponse order, boolean replayed) {
    }

    /**
     * Creates an order. With an Idempotency-Key, an identical retry returns the original
     * order (200, replayed=true); reusing the key with a different payload is a 409.
     * The fast check + unique index on (user_id, idem_key) make this race-safe: the
     * loser of a concurrent duplicate hits the index, re-reads and returns the winner's order.
     */
    public CreateResult create(AuthPrincipal principal, String idemKeyHeader, String requestHash, CreateOrderRequest request) {
        String key = idemKeyHeader == null || idemKeyHeader.isBlank() ? null : idemKeyHeader.trim();
        if (key != null && key.length() > 255) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 255 characters");
        }
        if (key != null) {
            Optional<IdempotencyKey> existing = idempotencyKeyRepository.findByUserIdAndIdemKey(principal.userId(), key);
            if (existing.isPresent()) {
                return replay(existing.get(), requestHash);
            }
        }
        try {
            OrderResponse response = transactionTemplate.execute(status -> doCreate(principal.userId(), key, requestHash, request));
            return new CreateResult(response, false);
        } catch (DataIntegrityViolationException ex) {
            if (key == null) {
                throw ex;
            }
            IdempotencyKey existing = idempotencyKeyRepository.findByUserIdAndIdemKey(principal.userId(), key)
                    .orElseThrow(() -> ex);
            return replay(existing, requestHash);
        }
    }

    private CreateResult replay(IdempotencyKey existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different request payload");
        }
        OrderView view = assignmentService.findView(existing.getOrderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order for this idempotency key no longer exists"));
        return new CreateResult(OrderMapper.toResponse(view), true);
    }

    private OrderResponse doCreate(UUID userId, String key, String requestHash, CreateOrderRequest request) {
        if (request.restaurantId() == null) {
            throw ApiException.badRequest("VALIDATION_ERROR", "restaurant_id is required");
        }
        Customer customer = customerService.findByUserId(userId)
                .orElseThrow(() -> ApiException.forbidden("Only customers can place orders"));
        Restaurant restaurant = restaurantService.getById(request.restaurantId());

        List<OrderItem> items = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO;
        for (CreateOrderRequest.ItemRequest requested : request.items()) {
            int quantity = requested.quantity() == null ? 1 : requested.quantity();
            if (quantity < 1) {
                throw ApiException.badRequest("INVALID_ITEM", "Item quantity must be at least 1");
            }
            OrderItem item = new OrderItem();
            item.setId(UUID.randomUUID());
            item.setQuantity(quantity);
            if (requested.menuItemId() != null) {
                MenuItem menuItem = restaurantService.getMenuItem(restaurant.getId(), requested.menuItemId());
                item.setMenuItemId(menuItem.getId());
                item.setName(menuItem.getName());
                item.setUnitPrice(menuItem.getPrice().setScale(2, RoundingMode.HALF_UP));
            } else {
                if (requested.name() == null || requested.name().isBlank() || requested.unitPrice() == null
                        || requested.unitPrice().signum() < 0) {
                    throw ApiException.badRequest("INVALID_ITEM", "Each item needs a valid menu_item_id, or name and unit_price");
                }
                item.setName(requested.name().trim());
                item.setUnitPrice(requested.unitPrice().setScale(2, RoundingMode.HALF_UP));
            }
            // Totals are always computed server-side from unit price x quantity.
            item.setLineTotal(item.getUnitPrice().multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.HALF_UP));
            subtotal = subtotal.add(item.getLineTotal());
            items.add(item);
        }

        BigDecimal deliveryFee = properties.delivery().fee().setScale(2, RoundingMode.HALF_UP);
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setCustomerId(customer.getId());
        order.setRestaurantId(restaurant.getId());
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setSubtotal(subtotal.setScale(2, RoundingMode.HALF_UP));
        order.setDeliveryFee(deliveryFee);
        order.setTotal(subtotal.add(deliveryFee).setScale(2, RoundingMode.HALF_UP));
        order.setCurrency(properties.delivery().currency());
        order.setDeliveryLat(request.deliveryLat());
        order.setDeliveryLng(request.deliveryLng());
        order.setNotes(request.notes());
        order.setPlacedAt(OffsetDateTime.now(ZoneOffset.UTC));
        orderRepository.save(order);

        items.forEach(item -> item.setOrderId(order.getId()));
        orderItemRepository.saveAll(items);

        if (key != null) {
            IdempotencyKey record = new IdempotencyKey();
            record.setId(UUID.randomUUID());
            record.setUserId(userId);
            record.setIdemKey(key);
            record.setRequestHash(requestHash);
            record.setOrderId(order.getId());
            record.setResponseStatus(201);
            record.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
            // Flush now so a concurrent duplicate fails inside this transaction, not at commit.
            idempotencyKeyRepository.saveAndFlush(record);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.getId());
        payload.put("customer_id", customer.getId());
        payload.put("restaurant_id", restaurant.getId());
        payload.put("total", order.getTotal());
        outboxService.record("ORDER", order.getId(), "ORDER_CREATED", payload);

        return OrderMapper.toResponse(assignmentService.toView(order, items));
    }

    @Transactional(readOnly = true)
    public OrderResponse get(AuthPrincipal principal, UUID orderId) {
        OrderView view = assignmentService.getView(orderId);
        assertCanRead(principal, view);
        return OrderMapper.toResponse(view);
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> list(AuthPrincipal principal, OrderStatus statusFilter) {
        List<OrderView> views = switch (principal.role()) {
            case CUSTOMER -> customerService.findByUserId(principal.userId())
                    .map(c -> assignmentService.listByCustomer(c.getId())).orElse(List.of());
            case RESTAURANT -> restaurantService.findByUserId(principal.userId())
                    .map(r -> assignmentService.listByRestaurant(r.getId(), statusFilter)).orElse(List.of());
            case RIDER -> riderService.findByUserId(principal.userId())
                    .map(r -> assignmentService.activeByRider(r.getId())).orElse(List.of());
            case ADMIN -> orderRepository.findAll().stream().map(assignmentService::toView).toList();
        };
        return views.stream().map(OrderMapper::toResponse).toList();
    }

    @Transactional
    public OrderResponse updateStatus(AuthPrincipal principal, UUID orderId, UpdateOrderStatusRequest request) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        OrderStatus from = order.getStatus();
        OrderStatus to = request.status();

        if (from == to && to != OrderStatus.CANCELLED) {
            // Idempotent repeat of the transition that already happened.
            assertCanRead(principal, assignmentService.toView(order));
            return OrderMapper.toResponse(assignmentService.toView(order));
        }
        if (to == OrderStatus.CANCELLED) {
            return OrderMapper.toResponse(cancelInternal(order, request.reason(), principal));
        }
        if (!from.canTransitionTo(to)) {
            throw ApiException.conflict("INVALID_TRANSITION", "Cannot transition order from " + from + " to " + to);
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        switch (to) {
            case ACCEPTED -> {
                requireRestaurantOrAdmin(order, principal);
                if (order.getPaymentStatus() != PaymentStatus.PAID) {
                    throw ApiException.conflict("PAYMENT_REQUIRED", "Order cannot be accepted before payment succeeds");
                }
                if (order.getAcceptedAt() == null) {
                    order.setAcceptedAt(now);
                }
            }
            case READY -> {
                requireRestaurantOrAdmin(order, principal);
                if (order.getAcceptedAt() == null) {
                    throw ApiException.conflict("INVALID_TRANSITION", "Order must be accepted before it can become READY");
                }
                order.setReadyAt(now);
                // Queue the dispatch job in the same transaction as the READY transition.
                dispatchPort.enqueueForReadyOrder(order.getId());
            }
            case PICKED_UP -> {
                requireAssignedRiderOrAdmin(order, principal);
                if (order.getRiderId() == null) {
                    throw ApiException.conflict("NO_RIDER_ASSIGNED", "Order cannot be picked up without an assigned rider");
                }
                order.setPickedUpAt(now);
            }
            case DELIVERED -> {
                requireAssignedRiderOrAdmin(order, principal);
                order.setDeliveredAt(now);
                dispatchPort.completeForOrder(order.getId());
            }
            default -> throw ApiException.conflict("INVALID_TRANSITION", "Cannot transition order from " + from + " to " + to);
        }

        order.setStatus(to);
        orderRepository.save(order);
        recordStatusChange(order, from, to);
        return OrderMapper.toResponse(assignmentService.toView(order));
    }

    private OrderView cancelInternal(Order order, String reason, AuthPrincipal principal) {
        OrderStatus from = order.getStatus();
        if (from.isTerminal()) {
            throw ApiException.conflict("INVALID_TRANSITION", "Order is already " + from);
        }
        if (from == OrderStatus.PICKED_UP) {
            throw ApiException.conflict("INVALID_TRANSITION", "Order cannot be cancelled after pickup");
        }
        boolean allowed = switch (principal.role()) {
            case ADMIN -> true;
            case CUSTOMER -> (from == OrderStatus.PLACED || from == OrderStatus.ACCEPTED)
                    && customerService.isOwner(order.getCustomerId(), principal.userId());
            case RESTAURANT -> restaurantService.isOwner(order.getRestaurantId(), principal.userId());
            case RIDER -> false;
        };
        if (!allowed) {
            throw ApiException.forbidden("You are not allowed to cancel this order");
        }

        order.setStatus(OrderStatus.CANCELLED);
        order.setCancelledAt(OffsetDateTime.now(ZoneOffset.UTC));
        order.setCancelReason(reason == null || reason.isBlank() ? "Cancelled by " + principal.role().name().toLowerCase() : reason);
        dispatchPort.cancelForOrder(order.getId());
        orderRepository.save(order);
        recordStatusChange(order, from, OrderStatus.CANCELLED);
        return assignmentService.toView(order);
    }

    private void recordStatusChange(Order order, OrderStatus from, OrderStatus to) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.getId());
        payload.put("from", from.name());
        payload.put("to", to.name());
        payload.put("at", OffsetDateTime.now(ZoneOffset.UTC).toString());
        outboxService.record("ORDER", order.getId(), "ORDER_STATUS_CHANGED", payload);
    }

    private void requireRestaurantOrAdmin(Order order, AuthPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        if (principal.role() != Role.RESTAURANT || !restaurantService.isOwner(order.getRestaurantId(), principal.userId())) {
            throw ApiException.forbidden("Only the restaurant that owns this order can perform this transition");
        }
    }

    private void requireAssignedRiderOrAdmin(Order order, AuthPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        if (principal.role() != Role.RIDER) {
            throw ApiException.forbidden("Only the assigned rider can perform this transition");
        }
        Optional<Rider> rider = riderService.findByUserId(principal.userId());
        if (rider.isEmpty() || order.getRiderId() == null || !order.getRiderId().equals(rider.get().getId())) {
            throw ApiException.forbidden("Only the assigned rider can perform this transition");
        }
    }

    private void assertCanRead(AuthPrincipal principal, OrderView view) {
        boolean allowed = switch (principal.role()) {
            case ADMIN -> true;
            case CUSTOMER -> customerService.findByUserId(principal.userId())
                    .map(c -> c.getId().equals(view.customerId())).orElse(false);
            case RESTAURANT -> restaurantService.isOwner(view.restaurantId(), principal.userId());
            case RIDER -> riderService.findByUserId(principal.userId())
                    .map(r -> r.getId().equals(view.riderId())).orElse(false);
        };
        if (!allowed) {
            throw ApiException.forbidden("You do not have access to this order");
        }
    }
}
