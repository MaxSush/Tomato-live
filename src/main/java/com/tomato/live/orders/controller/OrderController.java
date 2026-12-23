package com.tomato.live.orders.controller;

import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.orders.dto.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.service.OrderService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('CUSTOMER')")
    public OrderResponse createOrder(
            @AuthenticationPrincipal ActorPrincipal principal,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request)
    {
        return orderService.createOrder(principal.actorId(), idempotencyKey, request);
    }

    @GetMapping("/{id}")
    public OrderResponse getOrder(@PathVariable UUID id, @AuthenticationPrincipal ActorPrincipal principal)
    {
        return orderService.getOrder(id, principal);
    }
}
