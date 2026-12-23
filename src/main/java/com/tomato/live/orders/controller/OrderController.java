package com.tomato.live.orders.controller;

import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.orders.dto.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.dto.UpdateOrderStatusRequest;
import com.tomato.live.orders.service.OrderService;
import com.tomato.live.orders.service.OrderStatusService;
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
    private final OrderStatusService orderStatusService;

    public OrderController(OrderService orderService, OrderStatusService orderStatusService) {
        this.orderService = orderService;
        this.orderStatusService = orderStatusService;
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

    @PostMapping("/{id}/status")
    public OrderResponse updateStatus(
            @PathVariable UUID id,
            @AuthenticationPrincipal ActorPrincipal principal,
            @Valid @RequestBody UpdateOrderStatusRequest request)
    {
        return orderStatusService.updateStatus(id, request.status(), principal);
    }

}
