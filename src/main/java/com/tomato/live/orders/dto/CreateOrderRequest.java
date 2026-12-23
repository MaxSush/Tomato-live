package com.tomato.live.orders.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
        @NotNull(message = "restaurant_id is required")
        UUID restaurantId,

        @NotEmpty(message = "items must not be empty")
        @Valid
        List<OrderItemDto> items,

        @DecimalMin(value = "-90.0", message = "dropoff_lat must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "dropoff_lat must be between -90 and 90")
        Double dropoffLat,

        @DecimalMin(value = "-180.0", message = "dropoff_lng must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "dropoff_lng must be between -180 and 180")
        Double dropoffLng
)
{
}
