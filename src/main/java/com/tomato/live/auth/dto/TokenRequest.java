package com.tomato.live.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record TokenRequest(
        @NotBlank(message = "email must not be blank") @Email(message = "email must be valid") String email,
        @NotBlank(message = "password must not be blank") String password
)
{
}