package com.tomato.live.locations.controller;


import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.locations.dto.RiderLocationResponse;
import com.tomato.live.locations.dto.UpdateLocationRequest;
import com.tomato.live.locations.service.LocationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class LocationController {

    private final LocationService locationService;

    public LocationController(LocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    public RiderLocationResponse updateLocation(
            @PathVariable UUID id,
            @AuthenticationPrincipal ActorPrincipal principal,
            @Valid @RequestBody UpdateLocationRequest request)
    {
        boolean isOwnRider = principal.role() == Role.RIDER && principal.actorId().equals(id);
        boolean isAdmin = principal.role() == Role.ADMIN;
        if (!isOwnRider && !isAdmin) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Only the rider themselves or an admin can update this rider's location"
            );
        }
        return locationService.updateLocation(id, request.lat(), request.lng());
    }
}
