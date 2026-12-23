package com.tomato.live.auth.dto;

import com.tomato.live.auth.entity.Role;

import java.util.UUID;

public record TokenResponse(UUID id, Role role, String name, String token)
{
}
