package com.tomato.live.locations.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationResponse(
        UUID riderId,
        double lat,
        double lng,
        boolean online,
        Instant updatedAt
)
{
}
