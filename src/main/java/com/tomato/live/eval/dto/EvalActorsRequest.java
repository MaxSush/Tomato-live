package com.tomato.live.eval.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;

public record EvalActorsRequest(
        @Min(value = 0, message = "riders must be >= 0")
        Integer riders,

        @Min(value = 0, message = "restaurants must be >= 0")
        Integer restaurants,

        @Min(value = 0, message = "customers must be >= 0")
        Integer customers,

        @Valid
        CoordinatesDto near,

        @Min(value = 1, message = "rider_capacity must be >= 1")
        Integer riderCapacity
)
{
}
