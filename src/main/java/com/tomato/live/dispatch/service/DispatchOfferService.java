package com.tomato.live.dispatch.service;

import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.dispatch.dto.AcceptOfferResponse;
import com.tomato.live.dispatch.entity.DispatchOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DispatchOfferRepository;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.tracking.service.TrackingPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class DispatchOfferService {

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final DispatchQueuePublisher dispatchQueuePublisher;
    private final ActiveOrderCache activeOrderCache;
    private final TransactionTemplate transactionTemplate;
    private final LocationService locationService;
    private final TrackingPublisher trackingPublisher;

    public DispatchOfferService(OrderRepository orderRepository, RiderRepository riderRepository, DispatchOfferRepository dispatchOfferRepository, DispatchQueuePublisher dispatchQueuePublisher, ActiveOrderCache activeOrderCache, TransactionTemplate transactionTemplate, LocationService locationService, TrackingPublisher trackingPublisher) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.dispatchQueuePublisher = dispatchQueuePublisher;
        this.activeOrderCache = activeOrderCache;
        this.transactionTemplate = transactionTemplate;
        this.locationService = locationService;
        this.trackingPublisher = trackingPublisher;
    }

    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId)
    {
        // 1. Read immutable orderId first so we can acquire locks in deterministic order:
        //    orders -> riders -> dispatch_offers
        DispatchOffer lookup = dispatchOfferRepository.findById(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Dispatch offer not found"));

        if (!lookup.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This offer does not belong to the specified rider");
        }

        UUID orderId = lookup.getOrderId();

        AcceptOutcome outcome = transactionTemplate.execute(status -> {
            // Deterministic lock order: orders -> riders -> dispatch_offers
            Order order = orderRepository.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

            Rider rider = riderRepository.findByIdForUpdate(riderId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

            DispatchOffer offer = dispatchOfferRepository.findByIdForUpdate(offerId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Dispatch offer not found"));

            if (!offer.getRiderId().equals(riderId)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This offer does not belong to the specified rider");
            }

            if (offer.getStatus() == OfferStatus.EXPIRED) {
                throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "This dispatch offer has expired");
            }
            if (offer.getStatus() != OfferStatus.PENDING) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "OFFER_NOT_PENDING",
                        "Dispatch offer is no longer pending (current status: " + offer.getStatus() + ")"
                );
            }

            // Synchronous server-time expiry check (handles late accept even before 500ms scanner runs)
            Instant now = Instant.now();
            if (!offer.getExpiresAt().isAfter(now)) {
                offer.setStatus(OfferStatus.EXPIRED);
                dispatchOfferRepository.saveAndFlush(offer);
                boolean shouldRequeue = order.getStatus() == OrderStatus.READY && order.getRiderId() == null;
                return AcceptOutcome.expired(orderId, shouldRequeue);
            }

            if (order.getStatus() != OrderStatus.READY) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "ORDER_NOT_READY",
                        "Order is no longer READY for pickup (current status: " + order.getStatus() + ")"
                );
            }
            if (order.getRiderId() != null) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "ORDER_ALREADY_ASSIGNED",
                        "Order has already been assigned to a rider"
                );
            }
            if (rider.getActiveOrders() >= rider.getCapacity()) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "RIDER_CAPACITY_EXCEEDED",
                        "Rider has reached maximum active order capacity (" + rider.getCapacity() + ")"
                );
            }

            offer.setStatus(OfferStatus.ACCEPTED);
            order.setRiderId(riderId);
            rider.setActiveOrders(rider.getActiveOrders() + 1);

            dispatchOfferRepository.saveAndFlush(offer);
            orderRepository.saveAndFlush(order);
            riderRepository.saveAndFlush(rider);

            AcceptOfferResponse response = new AcceptOfferResponse(
                    offer.getId(),
                    order.getId(),
                    riderId,
                    offer.getStatus(),
                    order.getStatus(),
                    rider.getActiveOrders(),
                    rider.getCapacity()
            );
            return AcceptOutcome.accepted(response, order);
        });

        // Post-commit Redis updates (runs ONLY after Postgres COMMIT succeeded)
        dispatchQueuePublisher.removeOfferDeadline(offerId);

        if (outcome == null) {
            throw new IllegalStateException("Unexpected null accept outcome");
        }
        if (outcome.expired()) {
            if (outcome.shouldRequeue()) {
                dispatchQueuePublisher.enqueueOrder(outcome.orderId());
            }
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "This dispatch offer has expired");
        }

        activeOrderCache.addActiveOrder(riderId, outcome.acceptedOrder());
        trackingPublisher.publishRiderAssigned(
                outcome.acceptedOrder(),
                locationService.getRiderLocation(riderId)
        );

        return outcome.response();
    }

    /**
     * Atomically expires a timed-out PENDING offer using deterministic lock order (orders -> dispatch_offers)
     * and re-enqueues the order for the next nearest rider if still READY and unassigned.
     */
    public boolean expireOfferIfTimedOut(UUID offerId) {
        UUID orderId = dispatchOfferRepository.findOrderIdById(offerId).orElse(null);
        if (orderId == null) {
            dispatchQueuePublisher.removeOfferDeadline(offerId);
            return false;
        }

        ExpireOutcome outcome = transactionTemplate.execute(status -> {
            // Deterministic lock order: orders -> dispatch_offers
            Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
            DispatchOffer offer = dispatchOfferRepository.findByIdForUpdate(offerId).orElse(null);
            if (offer == null || offer.getStatus() != OfferStatus.PENDING) {
                return ExpireOutcome.removeDeadlineOnly();
            }

            if (offer.getExpiresAt().isAfter(Instant.now())) {
                return ExpireOutcome.noOp();
            }

            offer.setStatus(OfferStatus.EXPIRED);
            dispatchOfferRepository.saveAndFlush(offer);

            boolean shouldRequeue = order != null
                    && order.getStatus() == OrderStatus.READY
                    && order.getRiderId() == null;
            return ExpireOutcome.expired(shouldRequeue);
        });

        if (outcome == null || !outcome.removeDeadline()) {
            return false;
        }

        dispatchQueuePublisher.removeOfferDeadline(offerId);
        if (outcome.shouldRequeue()) {
            dispatchQueuePublisher.enqueueOrder(orderId);
        }
        return outcome.expired();
    }

    /**
     * Cancels any open PENDING offers when an order is cancelled.
     * Caller MUST already hold the FOR UPDATE lock on the orders row (preserving orders -> dispatch_offers).
     */
    public void cancelPendingOffersForLockedOrder(UUID orderId) {
        List<DispatchOffer> pendingOffers = dispatchOfferRepository.findByOrderIdAndStatusForUpdate(orderId, OfferStatus.PENDING);
        if (pendingOffers.isEmpty()) {
            return;
        }

        List<UUID> cancelledOfferIds = pendingOffers.stream().map(DispatchOffer::getId).toList();
        for (DispatchOffer offer : pendingOffers) {
            offer.setStatus(OfferStatus.CANCELLED);
        }
        dispatchOfferRepository.saveAllAndFlush(pendingOffers);

        runAfterCommit(() -> cancelledOfferIds.forEach(dispatchQueuePublisher::removeOfferDeadline));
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

    private record AcceptOutcome(
            boolean expired,
            UUID orderId,
            boolean shouldRequeue,
            AcceptOfferResponse response,
            Order acceptedOrder
    ) {
        static AcceptOutcome expired(UUID orderId, boolean shouldRequeue) {
            return new AcceptOutcome(true, orderId, shouldRequeue, null, null);
        }

        static AcceptOutcome accepted(AcceptOfferResponse response, Order order) {
            return new AcceptOutcome(false, order.getId(), false, response, order);
        }
    }

    private record ExpireOutcome(boolean expired, boolean removeDeadline, boolean shouldRequeue) {
        static ExpireOutcome noOp() {
            return new ExpireOutcome(false, false, false);
        }

        static ExpireOutcome removeDeadlineOnly() {
            return new ExpireOutcome(false, true, false);
        }

        static ExpireOutcome expired(boolean shouldRequeue) {
            return new ExpireOutcome(true, true, shouldRequeue);
        }
    }
}
