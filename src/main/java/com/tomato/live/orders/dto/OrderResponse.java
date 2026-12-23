package com.tomato.live.orders.dto;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        BigDecimal total,
        List<OrderItemDto> items,
        double pickupLat,
        double pickupLng,
        double dropoffLat,
        double dropoffLng,
        Instant createdAt,
        Instant updatedAt
)
{
}
