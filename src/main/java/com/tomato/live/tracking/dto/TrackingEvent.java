package com.tomato.live.tracking.dto;

import com.tomato.live.orders.entity.OrderStatus;

import java.time.Instant;
import java.util.UUID;

public record TrackingEvent(
        String eventType,
        UUID orderId,
        OrderStatus status,
        UUID riderId,
        Double riderLat,
        Double riderLng,
        Long etaSeconds,
        Instant timestamp
)
{
}
