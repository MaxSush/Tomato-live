package com.tomato.live.dispatch.controller;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.dispatch.dto.RiderOffersResponse;
import com.tomato.live.dispatch.service.DispatchService;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class DispatchController {

    private final DispatchService dispatchService;

    public DispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    public RiderOffersResponse getOffers(@PathVariable UUID id, @AuthenticationPrincipal ActorPrincipal principal)
    {
        boolean isOwnRider = principal.role() == Role.RIDER && principal.actorId().equals(id);
        boolean isAdmin = principal.role() == Role.ADMIN;
        if (!isOwnRider && !isAdmin) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Only the rider themselves or an admin can view this rider's offers"
            );
        }
        return dispatchService.getPendingOffersForRider(id);
    }
}
