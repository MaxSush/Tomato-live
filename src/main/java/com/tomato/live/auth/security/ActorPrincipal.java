package com.tomato.live.auth.security;

import com.tomato.live.auth.entity.Role;

import java.util.UUID;

public record ActorPrincipal(UUID actorId, Role role) {
}
