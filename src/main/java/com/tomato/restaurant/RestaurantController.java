package com.tomato.restaurant;

import com.tomato.common.security.AuthPrincipal;
import com.tomato.common.security.SecurityUtils;
import com.tomato.order.OrderMapper;
import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderStatus;
import com.tomato.order.dto.OrderResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/restaurants")
@Tag(name = "Restaurants", description = "Restaurant profile, menu and incoming orders")
public class RestaurantController {

    private final RestaurantService restaurantService;
    private final OrderQueryPort orderQueryPort;

    public RestaurantController(RestaurantService restaurantService, OrderQueryPort orderQueryPort) {
        this.restaurantService = restaurantService;
        this.orderQueryPort = orderQueryPort;
    }

    public record RestaurantView(UUID id, String name, String address, double lat, double lng, int prepTimeMinutes) {
        static RestaurantView from(Restaurant r) {
            return new RestaurantView(r.getId(), r.getName(), r.getAddress(), r.getLat(), r.getLng(), r.getPrepTimeMinutes());
        }
    }

    public record CreateMenuItemRequest(@NotBlank @Size(max = 160) String name, @NotNull @DecimalMin("0.0") BigDecimal price) {
    }

    @GetMapping("/{id}")
    @Operation(summary = "Restaurant profile")
    public RestaurantView get(@PathVariable UUID id) {
        return RestaurantView.from(restaurantService.getById(id));
    }

    @GetMapping("/{id}/menu")
    @Operation(summary = "Restaurant menu")
    public List<MenuItem> menu(@PathVariable UUID id) {
        return restaurantService.listMenu(id);
    }

    @PostMapping("/{id}/menu-items")
    @Operation(summary = "Add a menu item (restaurant owner only)")
    public ResponseEntity<MenuItem> addMenuItem(@PathVariable UUID id, @Valid @RequestBody CreateMenuItemRequest request) {
        AuthPrincipal principal = SecurityUtils.current();
        restaurantService.getOwned(id, principal.userId());
        return ResponseEntity.status(HttpStatus.CREATED).body(restaurantService.addMenuItem(id, request.name(), request.price()));
    }

    @GetMapping("/{id}/orders")
    @Operation(summary = "Incoming orders for the owning restaurant, optionally filtered by status")
    public List<OrderResponse> orders(@PathVariable UUID id, @RequestParam(required = false) OrderStatus status) {
        AuthPrincipal principal = SecurityUtils.current();
        restaurantService.getOwned(id, principal.userId());
        return orderQueryPort.listByRestaurant(id, status).stream().map(OrderMapper::toResponse).toList();
    }
}
