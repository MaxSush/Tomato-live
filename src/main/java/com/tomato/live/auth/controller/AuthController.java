package com.tomato.live.auth.controller;

import com.tomato.live.auth.dto.ActorSummary;
import com.tomato.live.auth.dto.RegisterRequest;
import com.tomato.live.auth.dto.TokenRequest;
import com.tomato.live.auth.dto.TokenResponse;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.auth.service.AuthService;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService)
    {
        this.authService = authService;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public TokenResponse register(@Valid @RequestBody RegisterRequest request) {
        return authService.register(request);
    }

    @PostMapping("/token")
    public TokenResponse login(@Valid @RequestBody TokenRequest request) {
        return authService.login(request);
    }

    @GetMapping("/me")
    public ActorSummary me(@AuthenticationPrincipal ActorPrincipal principal) {
        return authService.getActor(principal.actorId());
    }

    @GetMapping("/actors")
    @PreAuthorize("hasRole('ADMIN')")
    public List<ActorSummary> listActors() {
        return authService.listActors();
    }

}
