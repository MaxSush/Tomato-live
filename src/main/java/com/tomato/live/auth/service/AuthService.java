package com.tomato.live.auth.service;

import com.tomato.live.auth.dto.ActorSummary;
import com.tomato.live.auth.dto.RegisterRequest;
import com.tomato.live.auth.dto.TokenRequest;
import com.tomato.live.auth.dto.TokenResponse;
import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.common.error.ApiException;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class AuthService {

    private final ActorRepository actorRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(ActorRepository actorRepository, RiderRepository riderRepository, PasswordEncoder passwordEncoder, JwtService jwtService)
    {
        this.actorRepository = actorRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public TokenResponse register(RegisterRequest request)
    {
        if (request.role() == Role.ADMIN) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "ADMIN_REGISTRATION_FORBIDDEN",
                    "Admin accounts cannot be self-registered"
            );
        }

        String normalizedEmail = request.email().trim().toLowerCase();
        if (actorRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS", "Email is already registered");
        }

        Actor actor = actorRepository.save(new Actor(
                request.role(),
                request.name().trim(),
                normalizedEmail,
                passwordEncoder.encode(request.password()),
                request.lat(),
                request.lng()
        ));

        if (request.role() == Role.RIDER)
        {
            int capacity = (request.riderCapacity() != null) ? request.riderCapacity() : 2;
            riderRepository.save(new Rider(actor.getId(), capacity));
        }
        String token = jwtService.issueToken(actor.getId(), actor.getRole());
        return new TokenResponse(actor.getId(), actor.getRole(), actor.getName(), token);
    }

    @Transactional(readOnly = true)
    public TokenResponse login(TokenRequest request)
    {
        Actor actor = actorRepository.findByEmailIgnoreCase(request.email().trim())
                .orElseThrow(()
                        -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));

        if (actor.getPasswordHash() == null || !passwordEncoder.matches(request.password(), actor.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }

        String token = jwtService.issueToken(actor.getId(), actor.getRole());
        return new TokenResponse(actor.getId(), actor.getRole(), actor.getName(), token);
    }

    @Transactional(readOnly = true)
    public ActorSummary getActor(UUID actorId) {
        Actor actor = actorRepository.findById(actorId)
                .orElseThrow(()
                        -> new ApiException(HttpStatus.NOT_FOUND, "ACTOR_NOT_FOUND", "Actor not found"));
        return new ActorSummary(actor.getId(), actor.getRole(), actor.getName(), actor.getEmail());
    }

    @Transactional(readOnly = true)
    public List<ActorSummary> listActors() {
        return actorRepository.findAll().stream()
                .map(a
                        -> new ActorSummary(a.getId(), a.getRole(), a.getName(), a.getEmail()))
                .toList();
    }
}
