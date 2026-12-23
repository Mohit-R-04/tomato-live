package com.tomato.order.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
        @NotNull UUID restaurantId,
        @NotEmpty @Size(max = 50) List<@Valid @NotNull ItemRequest> items,
        @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double deliveryLat,
        @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double deliveryLng,
        @Size(max = 500) String notes) {

    public record ItemRequest(
            UUID menuItemId,
            @Size(max = 160) String name,
            @Min(1) @Max(100) Integer quantity,
            @DecimalMin("0.0") BigDecimal unitPrice) {
    }
}
