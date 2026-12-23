package com.tomato.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.security.SecurityUtils;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.dto.OrderResponse;
import com.tomato.order.dto.UpdateOrderStatusRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order creation, reads and the status state machine")
public class OrderController {

    private final OrderService orderService;
    private final ObjectMapper objectMapper;

    public OrderController(OrderService orderService, ObjectMapper objectMapper) {
        this.orderService = orderService;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    @Operation(summary = "Create an order. Send Idempotency-Key to make retries safe.")
    public ResponseEntity<OrderResponse> create(
            @RequestHeader(value = "Idempotency-Key", required = false)
            @Parameter(description = "Client-generated key; identical retries return the original order") String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        var principal = SecurityUtils.current();
        OrderService.CreateResult result = orderService.create(principal, idempotencyKey, hash(request), request);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Fetch an order (customer, owning restaurant, assigned rider or admin)")
    public OrderResponse get(@PathVariable UUID id) {
        return orderService.get(SecurityUtils.current(), id);
    }

    @GetMapping
    @Operation(summary = "List orders visible to the caller")
    public List<OrderResponse> list(@RequestParam(required = false) OrderStatus status) {
        return orderService.list(SecurityUtils.current(), status);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Move an order through the state machine",
            description = "PLACED -> ACCEPTED (restaurant, after payment) -> READY (restaurant, queues dispatch) -> "
                    + "PICKED_UP (assigned rider) -> DELIVERED (assigned rider). CANCELLED is allowed pre-pickup by the "
                    + "owning actor.")
    public OrderResponse updateStatus(@PathVariable UUID id, @Valid @RequestBody UpdateOrderStatusRequest request) {
        return orderService.updateStatus(SecurityUtils.current(), id, request);
    }

    private String hash(CreateOrderRequest request) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(objectMapper.writeValueAsString(request).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to hash idempotent request", e);
        }
    }
}
