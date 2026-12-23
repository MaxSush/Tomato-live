package com.tomato.live.orders.dto;

import jakarta.validation.constraints.*;

import java.math.BigDecimal;

public record OrderItemDto(
        @NotBlank(message = "name must not be blank")
        @Size(max = 120, message = "name must be at most 120 characters")
        String name,

        @NotNull(message = "quantity is required")
        @Min(value = 1, message = "quantity must be at least 1")
        Integer quantity,

        @NotNull(message = "unit_price is required")
        @DecimalMin(value = "0.01", message = "unit_price must be greater than 0")
        BigDecimal unitPrice
)
{
}
