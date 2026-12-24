package com.tomato.live.locations.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

public record UpdateLocationRequest(
        @NotNull(message = "lat is required")
        @DecimalMin(value = "-85.05112878", message = "lat must be between -85.05112878 and 85.05112878")
        @DecimalMax(value = "85.05112878", message = "lat must be between -85.05112878 and 85.05112878")
        Double lat,

        @NotNull(message = "lng is required")
        @DecimalMin(value = "-180.0", message = "lng must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "lng must be between -180 and 180")
        Double lng
)
{
}
