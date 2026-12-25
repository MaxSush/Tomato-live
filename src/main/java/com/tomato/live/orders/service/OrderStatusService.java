package com.tomato.live.orders.service;

import com.tomato.live.dispatch.service.ActiveOrderCache;
import com.tomato.live.dispatch.service.DispatchOfferService;
import com.tomato.live.dispatch.service.DispatchQueuePublisher;
import com.tomato.live.locations.dto.RiderLocationSnapshot;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.OrderStateMachine;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.tracking.service.TrackingPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderStatusService {

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final OrderMapper orderMapper;
    private final DispatchQueuePublisher dispatchQueuePublisher;
    private final DispatchOfferService dispatchOfferService;
    private final ActiveOrderCache activeOrderCache;
    private final LocationService locationService;
    private final TrackingPublisher trackingPublisher;

    public OrderStatusService(OrderRepository orderRepository,
                              RiderRepository riderRepository,
                              OrderMapper orderMapper,
                              DispatchQueuePublisher dispatchQueuePublisher,
                              DispatchOfferService dispatchOfferService,
                              ActiveOrderCache activeOrderCache, LocationService locationService, TrackingPublisher trackingPublisher) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.orderMapper = orderMapper;
        this.dispatchQueuePublisher = dispatchQueuePublisher;
        this.dispatchOfferService = dispatchOfferService;
        this.activeOrderCache = activeOrderCache;
        this.locationService = locationService;
        this.trackingPublisher = trackingPublisher;
    }

    @Transactional
    public OrderResponse updateStatus(UUID orderId, OrderStatus targetStatus, ActorPrincipal principal)
    {
        // Lock Order row first (canonical lock order: orders -> riders -> dispatch_offers)
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        authorizeActorForTarget(order, targetStatus, principal);

        if (!OrderStateMachine.canTransition(order.getStatus(), targetStatus)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_STATUS_TRANSITION",
                    "Cannot transition order from %s to %s".formatted(order.getStatus(), targetStatus)
            );
        }

        if (targetStatus == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "PAYMENT_NOT_SUCCEEDED",
                    "Order cannot be accepted until payment has succeeded"
            );
        }

        if (targetStatus == OrderStatus.PICKED_UP || targetStatus == OrderStatus.DELIVERED) {
            if (order.getRiderId() == null) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "NO_RIDER_ASSIGNED",
                        "Order has no assigned rider"
                );
            }
            if (principal.role() == Role.RIDER && !order.getRiderId().equals(principal.actorId())) {
                throw new ApiException(
                        HttpStatus.FORBIDDEN,
                        "FORBIDDEN",
                        "Only the assigned rider can update this order"
                );
            }
        }

        order.transitionTo(targetStatus, Instant.now());

        if ((targetStatus == OrderStatus.DELIVERED || targetStatus == OrderStatus.CANCELLED) && order.getRiderId() != null) {
            // Lock Rider row second (orders -> riders) and release capacity slot
            Rider rider = riderRepository.findByIdForUpdate(order.getRiderId())
                    .orElseThrow(() -> new IllegalStateException("Assigned rider record missing: " + order.getRiderId()));
            rider.decrementActiveOrders();
            riderRepository.save(rider);
        }

        if (targetStatus == OrderStatus.CANCELLED) {
            // Lock orders -> riders -> dispatch_offers and cancel open offers atomically
            dispatchOfferService.cancelPendingOffersForLockedOrder(order.getId());
        }

        Order saved = orderRepository.save(order);

        UUID finalOrderId = saved.getId();
        UUID assignedRiderId = saved.getRiderId();

        runAfterCommit(() -> {
            if (targetStatus == OrderStatus.PICKED_UP) {
                activeOrderCache.upsertActiveOrder(assignedRiderId, saved);
            } else if (targetStatus == OrderStatus.DELIVERED || targetStatus == OrderStatus.CANCELLED) {
                activeOrderCache.removeActiveOrder(assignedRiderId, finalOrderId);
            }

            Optional<RiderLocationSnapshot> riderLoc = assignedRiderId != null
                    ? locationService.getRiderLocation(assignedRiderId)
                    : Optional.empty();
            trackingPublisher.publishStatusUpdate(saved, riderLoc);

            // Enqueue dispatch AFTER publishing READY status so rider_assigned never precedes READY
            if (targetStatus == OrderStatus.READY) {
                dispatchQueuePublisher.enqueueOrder(finalOrderId);
            }
        });

        return orderMapper.toResponse(saved);
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void authorizeActorForTarget(Order order, OrderStatus targetStatus, ActorPrincipal principal)
    {
        if (principal.role() == Role.ADMIN) {
            return;
        }

        UUID actorId = principal.actorId();
        boolean allowed = switch (targetStatus) {
            case ACCEPTED, READY ->
                    principal.role() == Role.RESTAURANT && order.getRestaurantId().equals(actorId);
            case PICKED_UP, DELIVERED ->
                    principal.role() == Role.RIDER && (order.getRiderId() == null || order.getRiderId().equals(actorId));
            case CANCELLED ->
                    (principal.role() == Role.CUSTOMER && order.getCustomerId().equals(actorId))
                            || (principal.role() == Role.RESTAURANT && order.getRestaurantId().equals(actorId));
            case PLACED -> false;
        };

        if (!allowed) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "You do not have permission to set order status to " + targetStatus
            );
        }
    }
}
