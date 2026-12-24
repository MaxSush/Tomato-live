package com.tomato.live.dispatch.service;

import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.dispatch.config.DispatchProperties;
import com.tomato.live.dispatch.dto.OfferSummary;
import com.tomato.live.dispatch.dto.RiderOffersResponse;
import com.tomato.live.dispatch.entity.DispatchOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DispatchOfferRepository;
import com.tomato.live.locations.dto.NearbyRider;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final int GEO_CANDIDATE_LIMIT = 50;

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final LocationService locationService;
    private final DispatchQueuePublisher dispatchQueuePublisher;
    private final DispatchProperties dispatchProperties;

    public DispatchService(OrderRepository orderRepository, RiderRepository riderRepository, DispatchOfferRepository dispatchOfferRepository, LocationService locationService, DispatchQueuePublisher dispatchQueuePublisher, DispatchProperties dispatchProperties) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.locationService = locationService;
        this.dispatchQueuePublisher = dispatchQueuePublisher;
        this.dispatchProperties = dispatchProperties;
    }

    @Transactional
    public Optional<DispatchOffer> dispatchOrder(UUID orderId)
    {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }

        if (dispatchOfferRepository.existsByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
            return Optional.empty();
        }

        Set<UUID> excludedRiders = dispatchOfferRepository.findRiderIdsByOrderId(orderId);
        Optional<UUID> chosenRiderId = selectBestRider(order, excludedRiders);

        if (chosenRiderId.isEmpty()) {
            log.debug("No eligible online rider found for order {}", orderId);
            return Optional.empty();
        }

        Instant expiresAt = Instant.now().plusSeconds(dispatchProperties.effectiveOfferTtlSeconds());
        DispatchOffer savedOffer;
        try {
            savedOffer = dispatchOfferRepository.saveAndFlush(new DispatchOffer(orderId, chosenRiderId.get(), expiresAt));
        } catch (DataIntegrityViolationException ex) {
            // Partial unique index prevented duplicate PENDING/ACCEPTED offer
            log.debug("Offer already exists for order {}", orderId);
            return Optional.empty();
        }

        UUID offerId = savedOffer.getId();
        Runnable registerDeadline = () -> dispatchQueuePublisher.registerOfferDeadline(offerId, expiresAt);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    registerDeadline.run();
                }
            });
        } else {
            registerDeadline.run();
        }

        return Optional.of(savedOffer);
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getPendingOffersForRider(UUID riderId)
    {
        List<OfferSummary> offers = dispatchOfferRepository
                .findActiveOffersForRider(riderId, OfferStatus.PENDING, Instant.now())
                .stream()
                .map(o -> new OfferSummary(o.getId(), o.getOrderId()))
                .toList();
        return new RiderOffersResponse(offers);
    }

    private Optional<UUID> selectBestRider(Order order, Set<UUID> excludedRiders) {
        UUID bestBusyFallback = null;

        for (double radiusKm : dispatchProperties.effectiveSearchRadiiKm()) {
            List<NearbyRider> nearby = locationService.findNearestOnlineRiders(
                    order.getPickupLat(),
                    order.getPickupLng(),
                    radiusKm,
                    GEO_CANDIDATE_LIMIT
            );

            List<UUID> eligibleGeoIds = nearby.stream()
                    .map(NearbyRider::riderId)
                    .filter(id -> !excludedRiders.contains(id))
                    .toList();

            if (eligibleGeoIds.isEmpty()) {
                continue;
            }

            Map<UUID, Rider> ridersById = riderRepository.findAllById(eligibleGeoIds).stream()
                    .collect(Collectors.toMap(Rider::getActorId, Function.identity()));

            // Preserve nearest-first order from Redis GEOSEARCH; prefer idle (active_orders == 0)
            for (UUID candidateId : eligibleGeoIds) {
                Rider rider = ridersById.get(candidateId);
                if (rider == null || rider.getActiveOrders() >= rider.getCapacity()) {
                    continue;
                }
                if (rider.getActiveOrders() == 0) {
                    return Optional.of(candidateId);
                }
                if (bestBusyFallback == null) {
                    bestBusyFallback = candidateId;
                }
            }
        }

        return Optional.ofNullable(bestBusyFallback);
    }
}
