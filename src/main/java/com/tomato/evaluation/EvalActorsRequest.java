package com.tomato.evaluation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record EvalActorsRequest(
        @Min(0) @Max(500) Integer riders,
        @Min(0) @Max(200) Integer restaurants,
        @Min(0) @Max(1000) Integer customers,
        @Valid Near near,
        @Min(1) @Max(20) Integer riderCapacity) {

    public record Near(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng) {
    }
}
