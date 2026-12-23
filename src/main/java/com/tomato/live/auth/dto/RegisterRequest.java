package com.tomato.live.auth.dto;

import com.tomato.live.auth.entity.Role;
import jakarta.validation.constraints.*;

public record RegisterRequest(
        @NotNull(message = "role is required") Role role,
        @NotBlank(message = "name must not be blank") @Size(max = 120) String name,
        @NotBlank(message = "email must not be blank") @Email(message = "email must be valid") String email,
        @NotBlank(message = "password must not be blank") @Size(min = 6, max = 100) String password,
        @Min(value = 1, message = "rider_capacity must be at least 1") Integer riderCapacity,
        Double lat,
        Double lng
)
{
}
