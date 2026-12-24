package com.tomato.live.locations.dto;

import java.util.UUID;

public record NearbyRider(
        UUID riderId,
        double lat,
        double lng,
        double distanceKm
)
{
}
