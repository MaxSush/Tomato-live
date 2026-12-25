package com.tomato.live.tracking.controller;

import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.tracking.service.TrackingSseService;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

    private final TrackingSseService trackingSseService;

    public TrackingController(TrackingSseService trackingSseService) {
        this.trackingSseService = trackingSseService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal ActorPrincipal principal) {
        return trackingSseService.subscribe(id, principal);
    }

}
