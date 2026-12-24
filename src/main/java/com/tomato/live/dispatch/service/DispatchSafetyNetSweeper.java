package com.tomato.live.dispatch.service;

import com.tomato.live.dispatch.repository.DispatchOfferRepository;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

@Component
public class DispatchSafetyNetSweeper {

    private static final Logger log = LoggerFactory.getLogger(DispatchSafetyNetSweeper.class);

    private final DispatchOfferRepository dispatchOfferRepository;
    private final OrderRepository orderRepository;
    private final DispatchOfferService dispatchOfferService;
    private final DispatchQueuePublisher dispatchQueuePublisher;
    private final ActiveOrderCache activeOrderCache;
    private final TransactionTemplate transactionTemplate;

    public DispatchSafetyNetSweeper(DispatchOfferRepository dispatchOfferRepository, OrderRepository orderRepository, DispatchOfferService dispatchOfferService, DispatchQueuePublisher dispatchQueuePublisher, ActiveOrderCache activeOrderCache, TransactionTemplate transactionTemplate) {
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.orderRepository = orderRepository;
        this.dispatchOfferService = dispatchOfferService;
        this.dispatchQueuePublisher = dispatchQueuePublisher;
        this.activeOrderCache = activeOrderCache;
        this.transactionTemplate = transactionTemplate;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.sweeper-interval-ms:10000}")
    public void sweep() {
        try {
            expireMissedOffers();
            requeueStrandedReadyOrders();
            rehydrateActiveOrderCache();
        } catch (Exception ex) {
            log.warn("Safety-net sweeper cycle failed: {}", ex.getMessage());
        }
    }

    public void expireMissedOffers() {
        List<UUID> expiredOfferIds = dispatchOfferRepository.findExpiredPendingOfferIds(Instant.now());
        for (UUID offerId : expiredOfferIds) {
            dispatchOfferService.expireOfferIfTimedOut(offerId);
        }
    }

    public void requeueStrandedReadyOrders() {
        List<UUID> strandedOrderIds = transactionTemplate.execute(
                status -> orderRepository.findStrandedReadyOrderIdsForUpdateSkipLocked()
        );
        if (strandedOrderIds == null || strandedOrderIds.isEmpty()) {
            return;
        }
        for (UUID orderId : strandedOrderIds) {
            dispatchQueuePublisher.enqueueOrder(orderId);
        }
    }

    public void rehydrateActiveOrderCache() {
        List<Order> activeOrders = orderRepository.findActiveAssignedOrders(
                EnumSet.of(OrderStatus.READY, OrderStatus.PICKED_UP)
        );
        for (Order order : activeOrders) {
            activeOrderCache.rehydrateActiveOrder(order.getRiderId(), order);
        }
    }

}
