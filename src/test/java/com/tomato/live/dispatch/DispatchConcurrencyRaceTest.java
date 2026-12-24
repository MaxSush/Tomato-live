package com.tomato.live.dispatch;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.dispatch.entity.DispatchOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DispatchOfferRepository;
import com.tomato.live.dispatch.service.ActiveOrderCache;
import com.tomato.live.dispatch.service.DispatchOfferService;
import com.tomato.live.dispatch.service.DispatchQueuePublisher;
import com.tomato.live.dispatch.service.DispatchSafetyNetSweeper;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.dispatch.service.DispatchStreamWorker;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.service.OrderStatusService;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = {
        "app.dispatch.poll-interval-ms=600000",
        "app.dispatch.timeout-scan-interval-ms=600000",
        "app.dispatch.sweeper-interval-ms=600000"
})
class DispatchConcurrencyRaceTest extends AbstractIntegrationTest {

    @Autowired private ActorRepository actorRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private IdempotencyKeyRepository idempotencyKeyRepository;
    @Autowired private DispatchOfferRepository dispatchOfferRepository;
    @Autowired private DispatchService dispatchService;
    @Autowired private DispatchOfferService dispatchOfferService;
    @Autowired private DispatchQueuePublisher dispatchQueuePublisher;
    @Autowired private DispatchSafetyNetSweeper dispatchSafetyNetSweeper;
    @Autowired private DispatchStreamWorker dispatchStreamWorker;
    @Autowired private OrderStatusService orderStatusService;
    @Autowired private LocationService locationService;
    @Autowired private ActiveOrderCache activeOrderCache;
    @Autowired private StringRedisTemplate redisTemplate;

    private Actor customer;
    private Actor restaurant;

    @BeforeEach
    void setUp() {
        cleanState();
        customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha-race@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Hub", "spice-race@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
    }

    @AfterEach
    void tearDown() {
        cleanState();
    }

    private void cleanState() {
        dispatchOfferRepository.deleteAll();
        idempotencyKeyRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        actorRepository.deleteAll();
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @Test
    void concurrentAcceptsOnSameOrderAllowExactlyOneWinnerAndUniqueIndexBlocksDuplicatePendingOffers() throws Exception {
        Actor rider1 = createRider("race1-r1@tomato.test", 2);
        Actor rider2 = createRider("race1-r2@tomato.test", 2);
        Order order = createReadyOrder();

        DispatchOffer offer1 = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider1.getId(), Instant.now().plusSeconds(30)));

        // DB partial unique index prevents a second simultaneous PENDING offer on the same order
        assertThatThrownBy(() -> dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider2.getId(), Instant.now().plusSeconds(30))))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 8 concurrent threads race to accept the same offer simultaneously
        int threads = 8;
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            tasks.add(() -> {
                try {
                    dispatchOfferService.acceptOffer(rider1.getId(), offer1.getId());
                    successes.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT) {
                        conflicts.incrementAndGet();
                    } else {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            });
        }

        runConcurrently(tasks);

        assertThat(unexpectedErrors).isEmpty();
        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);

        Order updatedOrder = orderRepository.findById(order.getId()).orElseThrow();
        Rider updatedRider = riderRepository.findById(rider1.getId()).orElseThrow();
        assertThat(updatedOrder.getRiderId()).isEqualTo(rider1.getId());
        assertThat(updatedRider.getActiveOrders()).isEqualTo(1);

        long acceptedOffers = dispatchOfferRepository.findAll().stream()
                .filter(o -> o.getOrderId().equals(order.getId()) && o.getStatus() == OfferStatus.ACCEPTED)
                .count();
        assertThat(acceptedOffers).isEqualTo(1);
        assertThat(activeOrderCache.getActiveOrderIds(rider1.getId())).containsExactly(order.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(order.getId())).containsEntry("status", "READY");

        // Second partial unique index prevents a second simultaneous ACCEPTED offer on the same order
        DispatchOffer duplicateAccepted = new DispatchOffer(order.getId(), rider2.getId(), Instant.now().plusSeconds(30));
        duplicateAccepted.setStatus(OfferStatus.ACCEPTED);
        assertThatThrownBy(() -> dispatchOfferRepository.saveAndFlush(duplicateAccepted))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void singleRiderWithCapacityTwoAcceptingFiveOffersSimultaneouslyCapsAtTwo() throws Exception {
        Actor rider = createRider("cap-r1@tomato.test", 2);

        List<Order> orders = new ArrayList<>();
        List<DispatchOffer> offers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Order order = createReadyOrder();
            orders.add(order);
            offers.add(dispatchOfferRepository.saveAndFlush(
                    new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30))));
        }

        AtomicInteger successes = new AtomicInteger();
        AtomicInteger capacityConflicts = new AtomicInteger();
        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

        List<Callable<Void>> tasks = new ArrayList<>();
        for (DispatchOffer offer : offers) {
            tasks.add(() -> {
                try {
                    dispatchOfferService.acceptOffer(rider.getId(), offer.getId());
                    successes.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT
                            && "RIDER_CAPACITY_EXCEEDED".equals(ex.getErrorCode())) {
                        capacityConflicts.incrementAndGet();
                    } else {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            });
        }

        runConcurrently(tasks);

        assertThat(unexpectedErrors).isEmpty();
        assertThat(successes.get()).isEqualTo(2);
        assertThat(capacityConflicts.get()).isEqualTo(3);

        Rider updatedRider = riderRepository.findById(rider.getId()).orElseThrow();
        assertThat(updatedRider.getActiveOrders()).isEqualTo(2);

        List<Order> assignedOrders = orderRepository.findAllById(orders.stream().map(Order::getId).toList())
                .stream()
                .filter(o -> rider.getId().equals(o.getRiderId()))
                .toList();
        assertThat(assignedOrders).hasSize(2);

        Set<String> cachedOrderIds = activeOrderCache.getActiveOrderIds(rider.getId());
        assertThat(cachedOrderIds).containsExactlyInAnyOrderElementsOf(
                assignedOrders.stream().map(o -> o.getId().toString()).toList());
    }

    @Test
    void simultaneousAcceptVsTimeoutScannerNeverDoubleAssignsOrOverwritesAccepted() throws Exception {
        int rounds = 20;
        for (int round = 0; round < rounds; round++) {
            Actor rider = createRider("timeout-race-" + round + "@tomato.test", 2);
            Order order = createReadyOrder();

            // Place expiresAt right on the race boundary so some rounds are won by accept and others by timeout
            DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                    new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusMillis(4)));

            AtomicInteger acceptSucceeded = new AtomicInteger();
            AtomicInteger acceptConflict = new AtomicInteger();
            AtomicInteger expireSucceeded = new AtomicInteger();
            List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

            Callable<Void> acceptTask = () -> {
                try {
                    dispatchOfferService.acceptOffer(rider.getId(), offer.getId());
                    acceptSucceeded.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT) {
                        acceptConflict.incrementAndGet();
                    } else {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> expireTask = () -> {
                try {
                    if (dispatchOfferService.expireOfferIfTimedOut(offer.getId())) {
                        expireSucceeded.incrementAndGet();
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            runConcurrently(List.of(acceptTask, expireTask));

            assertThat(unexpectedErrors).as("Round %d unexpected errors", round).isEmpty();
            assertThat(acceptSucceeded.get() + acceptConflict.get()).isEqualTo(1);

            DispatchOffer finalOffer = dispatchOfferRepository.findById(offer.getId()).orElseThrow();
            Order finalOrder = orderRepository.findById(order.getId()).orElseThrow();
            Rider finalRider = riderRepository.findById(rider.getId()).orElseThrow();

            if (acceptSucceeded.get() == 1) {
                // Accept won: expireOfferIfTimedOut MUST NOT overwrite ACCEPTED back to EXPIRED
                assertThat(expireSucceeded.get()).isZero();
                assertThat(finalOffer.getStatus()).isEqualTo(OfferStatus.ACCEPTED);
                assertThat(finalOrder.getRiderId()).isEqualTo(rider.getId());
                assertThat(finalRider.getActiveOrders()).isEqualTo(1);
                assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(order.getId().toString());
            } else {
                // Timeout won (either via scanner or synchronous late-accept expiry)
                assertThat(finalOffer.getStatus()).isEqualTo(OfferStatus.EXPIRED);
                assertThat(finalOrder.getRiderId()).isNull();
                assertThat(finalRider.getActiveOrders()).isZero();
                assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).isEmpty();
                assertThat(activeOrderCache.getOrderRoute(order.getId())).isEmpty();
            }
        }
    }

    @Test
    void simultaneousAcceptVsCancelHasZeroDeadlocksAndNoGhostRedisState() throws Exception {
        ActorPrincipal customerPrincipal = new ActorPrincipal(customer.getId(), Role.CUSTOMER);
        int rounds = 15;

        for (int round = 0; round < rounds; round++) {
            Actor rider = createRider("cancel-race-" + round + "@tomato.test", 2);
            Order order = createReadyOrder();
            DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                    new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30)));

            List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

            Callable<Void> acceptTask = () -> {
                try {
                    dispatchOfferService.acceptOffer(rider.getId(), offer.getId());
                } catch (ApiException ex) {
                    if (ex.getStatus() != HttpStatus.CONFLICT) {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> cancelTask = () -> {
                try {
                    orderStatusService.updateStatus(order.getId(), OrderStatus.CANCELLED, customerPrincipal);
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            runConcurrently(List.of(acceptTask, cancelTask));

            // Regardless of which thread acquired the orders lock first:
            // - Zero deadlocks / unexpected errors
            // - Order ends CANCELLED
            // - Rider active_orders is 0 (either never incremented or released on cancel)
            // - Redis rider:active_orders does NOT contain the cancelled order (tombstone protected!)
            assertThat(unexpectedErrors).as("Round %d unexpected errors", round).isEmpty();
            assertThat(orderRepository.findById(order.getId()).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.CANCELLED);
            assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders())
                    .isZero();
            assertThat(activeOrderCache.getActiveOrderIds(rider.getId()))
                    .doesNotContain(order.getId().toString());
            assertThat(activeOrderCache.getOrderRoute(order.getId())).isEmpty();
            assertThat(redisTemplate.hasKey(ActiveOrderCache.orderClosedKey(order.getId()))).isTrue();
        }
    }

    @Test
    void parallelDispatchWorkersAndConcurrentAcceptsNeverDuplicateOffersOrExceedCapacity() throws Exception {
        // 6 riders x capacity 2 = 12 total fleet slots; 15 READY orders competing for them
        List<Actor> riders = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Actor rider = createRider("fleet-r" + i + "@tomato.test", 2);
            riders.add(rider);
            locationService.updateLocation(rider.getId(), 12.9716 + (i * 0.0005), 77.5946);
        }

        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            orders.add(createReadyOrder());
        }

        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

        // Wave 1: 8 parallel threads dispatch all 15 orders twice simultaneously (30 overlapping jobs)
        List<Callable<Void>> dispatchTasks = new ArrayList<>();
        for (int dup = 0; dup < 2; dup++) {
            for (Order order : orders) {
                dispatchTasks.add(() -> {
                    try {
                        dispatchService.dispatchOrder(order.getId());
                    } catch (Throwable t) {
                        unexpectedErrors.add(t);
                    }
                    return null;
                });
            }
        }
        runWithPool(8, dispatchTasks);

        // Wave 2: All created PENDING offers are accepted concurrently across 8 threads
        List<DispatchOffer> pendingOffers = dispatchOfferRepository.findAll().stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .toList();
        assertThat(pendingOffers).hasSize(15);

        List<Callable<Void>> acceptTasks = new ArrayList<>();
        for (DispatchOffer offer : pendingOffers) {
            acceptTasks.add(() -> {
                try {
                    dispatchOfferService.acceptOffer(offer.getRiderId(), offer.getId());
                } catch (ApiException ex) {
                    if (ex.getStatus() != HttpStatus.CONFLICT) {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            });
        }
        runWithPool(8, acceptTasks);

        assertThat(unexpectedErrors).isEmpty();

        // Global invariant audit across PostgreSQL
        List<DispatchOffer> allOffers = dispatchOfferRepository.findAll();
        Map<UUID, List<DispatchOffer>> offersByOrder = allOffers.stream()
                .collect(Collectors.groupingBy(DispatchOffer::getOrderId));

        for (Order order : orders) {
            Order freshOrder = orderRepository.findById(order.getId()).orElseThrow();
            List<DispatchOffer> orderOffers = offersByOrder.getOrDefault(order.getId(), List.of());

            long pendingCount = orderOffers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();
            long acceptedCount = orderOffers.stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();

            assertThat(pendingCount).isLessThanOrEqualTo(1);
            assertThat(acceptedCount).isLessThanOrEqualTo(1);

            if (freshOrder.getRiderId() != null) {
                assertThat(acceptedCount).isEqualTo(1);
                DispatchOffer acceptedOffer = orderOffers.stream()
                        .filter(o -> o.getStatus() == OfferStatus.ACCEPTED)
                        .findFirst()
                        .orElseThrow();
                assertThat(acceptedOffer.getRiderId()).isEqualTo(freshOrder.getRiderId());
            } else {
                assertThat(acceptedCount).isZero();
            }
        }

        List<Rider> freshRiders = riderRepository.findAllById(riders.stream().map(Actor::getId).toList());
        int sumRiderActiveOrders = 0;
        for (Rider rider : freshRiders) {
            assertThat(rider.getActiveOrders()).isBetween(0, rider.getCapacity());
            sumRiderActiveOrders += rider.getActiveOrders();
        }

        long totalAssignedOrders = orderRepository.findAllById(orders.stream().map(Order::getId).toList())
                .stream()
                .filter(o -> o.getRiderId() != null)
                .count();
        long totalAcceptedOffers = allOffers.stream()
                .filter(o -> o.getStatus() == OfferStatus.ACCEPTED)
                .count();

        assertThat(sumRiderActiveOrders)
                .isPositive()
                .isLessThanOrEqualTo(12)
                .isEqualTo((int) totalAssignedOrders)
                .isEqualTo((int) totalAcceptedOffers);

        assertPostgresRedisParity(riders, orders, allOffers);
    }

    @Test
    void distributedMultiZoneParallelDispatchAndAcceptsPreserveGlobalPostgresAndRedisInvariants() throws Exception {
        // 6 zones spaced ~27.8 km apart (> 12 km max search radius) so every rider competes in their own zone
        List<Actor> riders = new ArrayList<>();
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            double lat = 12.9716 + (i * 0.25);
            double lng = 77.5946;
            Actor rider = createRider("zone-r" + i + "@tomato.test", 2);
            riders.add(rider);
            locationService.updateLocation(rider.getId(), lat, lng);

            for (int j = 0; j < 3; j++) {
                orders.add(createOrderAt(OrderStatus.READY, lat, lng));
            }
        }

        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

        // Wave 1: 8 parallel threads dispatch all 18 orders twice (36 overlapping dispatch calls)
        List<Callable<Void>> dispatchTasks = new ArrayList<>();
        for (int dup = 0; dup < 2; dup++) {
            for (Order order : orders) {
                dispatchTasks.add(() -> {
                    try {
                        dispatchService.dispatchOrder(order.getId());
                    } catch (Throwable t) {
                        unexpectedErrors.add(t);
                    }
                    return null;
                });
            }
        }
        runWithPool(8, dispatchTasks);

        List<DispatchOffer> pendingOffers = dispatchOfferRepository.findAll().stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .toList();
        assertThat(pendingOffers).hasSize(18);
        assertThat(pendingOffers.stream().map(DispatchOffer::getRiderId).distinct()).hasSize(6);

        // Wave 2: 8 parallel threads accept all 18 offers; each capacity-2 rider must win exactly 2
        List<Callable<Void>> acceptTasks = new ArrayList<>();
        for (DispatchOffer offer : pendingOffers) {
            acceptTasks.add(() -> {
                try {
                    dispatchOfferService.acceptOffer(offer.getRiderId(), offer.getId());
                } catch (ApiException ex) {
                    if (ex.getStatus() != HttpStatus.CONFLICT
                            || !"RIDER_CAPACITY_EXCEEDED".equals(ex.getErrorCode())) {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            });
        }
        runWithPool(8, acceptTasks);

        assertThat(unexpectedErrors).isEmpty();

        List<DispatchOffer> allOffers = dispatchOfferRepository.findAll();
        List<Rider> freshRiders = riderRepository.findAllById(riders.stream().map(Actor::getId).toList());
        for (Rider rider : freshRiders) {
            assertThat(rider.getActiveOrders()).isEqualTo(2);
        }

        long acceptedCount = allOffers.stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();
        assertThat(acceptedCount).isEqualTo(12);

        assertPostgresRedisParity(riders, orders, allOffers);
    }

    @Test
    void simultaneousPickedUpVsCancelAndSweeperNeverDowngradesOrResurrects() throws Exception {
        ActorPrincipal customerPrincipal = new ActorPrincipal(customer.getId(), Role.CUSTOMER);
        int rounds = 15;

        for (int round = 0; round < rounds; round++) {
            Actor rider = createRider("pick-cancel-" + round + "@tomato.test", 2, 1);
            ActorPrincipal riderPrincipal = new ActorPrincipal(rider.getId(), Role.RIDER);
            Order order = createOrderAt(OrderStatus.READY, restaurant.getLat(), restaurant.getLng());
            order.setRiderId(rider.getId());
            order = orderRepository.saveAndFlush(order);
            activeOrderCache.addActiveOrder(rider.getId(), order);

            UUID orderId = order.getId();
            List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

            Callable<Void> pickUpTask = () -> {
                try {
                    orderStatusService.updateStatus(orderId, OrderStatus.PICKED_UP, riderPrincipal);
                } catch (ApiException ex) {
                    if (ex.getStatus() != HttpStatus.CONFLICT) {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> cancelTask = () -> {
                try {
                    orderStatusService.updateStatus(orderId, OrderStatus.CANCELLED, customerPrincipal);
                } catch (ApiException ex) {
                    if (ex.getStatus() != HttpStatus.CONFLICT) {
                        unexpectedErrors.add(ex);
                    }
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> sweepTask = () -> {
                try {
                    dispatchSafetyNetSweeper.rehydrateActiveOrderCache();
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            runConcurrently(List.of(pickUpTask, cancelTask, sweepTask));

            assertThat(unexpectedErrors).as("Round %d unexpected errors", round).isEmpty();
            Order finalOrder = orderRepository.findById(orderId).orElseThrow();
            Rider finalRider = riderRepository.findById(rider.getId()).orElseThrow();

            if (finalOrder.getStatus() == OrderStatus.PICKED_UP) {
                assertThat(finalRider.getActiveOrders()).isEqualTo(1);
                assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(orderId.toString());
                assertThat(activeOrderCache.getOrderRoute(orderId)).containsEntry("status", "PICKED_UP");
            } else {
                assertThat(finalOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);
                assertThat(finalRider.getActiveOrders()).isZero();
                assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).doesNotContain(orderId.toString());
                assertThat(activeOrderCache.getOrderRoute(orderId)).isEmpty();
                assertThat(redisTemplate.hasKey(ActiveOrderCache.orderClosedKey(orderId))).isTrue();
            }
        }
    }

    @Test
    void simultaneousDeliveredVsSweeperAndStaleUpsertNeverResurrectsClosedOrder() throws Exception {
        int rounds = 15;

        for (int round = 0; round < rounds; round++) {
            Actor rider = createRider("deliv-race-" + round + "@tomato.test", 2, 1);
            ActorPrincipal riderPrincipal = new ActorPrincipal(rider.getId(), Role.RIDER);
            Order order = createOrderAt(OrderStatus.PICKED_UP, restaurant.getLat(), restaurant.getLng());
            order.setRiderId(rider.getId());
            order = orderRepository.saveAndFlush(order);
            activeOrderCache.addActiveOrder(rider.getId(), order);

            Order stalePickedUpSnapshot = orderRepository.findById(order.getId()).orElseThrow();
            UUID orderId = order.getId();
            List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

            Callable<Void> deliverTask = () -> {
                try {
                    orderStatusService.updateStatus(orderId, OrderStatus.DELIVERED, riderPrincipal);
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> sweepTask = () -> {
                try {
                    dispatchSafetyNetSweeper.rehydrateActiveOrderCache();
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> staleUpsertTask = () -> {
                try {
                    activeOrderCache.upsertActiveOrder(rider.getId(), stalePickedUpSnapshot);
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            runConcurrently(List.of(deliverTask, sweepTask, staleUpsertTask));

            assertThat(unexpectedErrors).as("Round %d unexpected errors", round).isEmpty();
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.DELIVERED);
            assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isZero();
            assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).doesNotContain(orderId.toString());
            assertThat(activeOrderCache.getOrderRoute(orderId)).isEmpty();
            assertThat(redisTemplate.hasKey(ActiveOrderCache.orderClosedKey(orderId))).isTrue();
        }
    }

    @Test
    void simultaneousCancelVsExpireOfferHasZeroDeadlocksAndCleansZset() throws Exception {
        ActorPrincipal customerPrincipal = new ActorPrincipal(customer.getId(), Role.CUSTOMER);
        int rounds = 15;

        for (int round = 0; round < rounds; round++) {
            Actor rider = createRider("cancel-exp-" + round + "@tomato.test", 2);
            Order order = createReadyOrder();
            Instant past = Instant.now().minusSeconds(1);
            DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                    new DispatchOffer(order.getId(), rider.getId(), past));
            dispatchQueuePublisher.registerOfferDeadline(offer.getId(), past);

            List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

            Callable<Void> cancelTask = () -> {
                try {
                    orderStatusService.updateStatus(order.getId(), OrderStatus.CANCELLED, customerPrincipal);
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            Callable<Void> expireTask = () -> {
                try {
                    dispatchOfferService.expireOfferIfTimedOut(offer.getId());
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
                return null;
            };

            runConcurrently(List.of(cancelTask, expireTask));

            assertThat(unexpectedErrors).as("Round %d unexpected errors", round).isEmpty();
            Order finalOrder = orderRepository.findById(order.getId()).orElseThrow();
            DispatchOffer finalOffer = dispatchOfferRepository.findById(offer.getId()).orElseThrow();

            assertThat(finalOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(finalOrder.getRiderId()).isNull();
            assertThat(finalOffer.getStatus()).isIn(OfferStatus.EXPIRED, OfferStatus.CANCELLED);
            assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isZero();
            assertThat(redisTemplate.opsForZSet()
                    .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, offer.getId().toString())).isNull();
        }
    }

    @Test
    void concurrentStreamWorkerPollingWithDuplicateEnqueuesNeverDuplicatesOffers() throws Exception {
        dispatchStreamWorker.ensureConsumerGroup();

        Actor rider1 = createRider("stream-r1@tomato.test", 2);
        Actor rider2 = createRider("stream-r2@tomato.test", 2);
        locationService.updateLocation(rider1.getId(), 12.9718, 77.5946);
        locationService.updateLocation(rider2.getId(), 12.9725, 77.5946);

        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Order order = createReadyOrder();
            orders.add(order);
            dispatchQueuePublisher.enqueueOrder(order.getId());
            dispatchQueuePublisher.enqueueOrder(order.getId());
        }

        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());
        List<Callable<Void>> pollTasks = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            pollTasks.add(() -> {
                try {
                    for (int i = 0; i < 5; i++) {
                        dispatchStreamWorker.pollDispatchStream();
                    }
                } catch (Throwable ex) {
                    unexpectedErrors.add(ex);
                }
                return null;
            });
        }

        runConcurrently(pollTasks);

        assertThat(unexpectedErrors).isEmpty();
        List<DispatchOffer> allOffers = dispatchOfferRepository.findAll();
        assertThat(allOffers).hasSize(10);
        for (Order order : orders) {
            long pendingForOrder = allOffers.stream()
                    .filter(o -> o.getOrderId().equals(order.getId()) && o.getStatus() == OfferStatus.PENDING)
                    .count();
            assertThat(pendingForOrder).isEqualTo(1);
        }
    }

    private void assertPostgresRedisParity(List<Actor> riders, List<Order> orders, List<DispatchOffer> allOffers) {
        List<Order> freshOrders = orderRepository.findAllById(orders.stream().map(Order::getId).toList());
        for (Actor rider : riders) {
            List<String> expectedAssignedIds = freshOrders.stream()
                    .filter(o -> rider.getId().equals(o.getRiderId()))
                    .map(o -> o.getId().toString())
                    .toList();
            assertThat(activeOrderCache.getActiveOrderIds(rider.getId()))
                    .containsExactlyInAnyOrderElementsOf(expectedAssignedIds);
        }

        for (DispatchOffer offer : allOffers) {
            if (offer.getStatus() == OfferStatus.ACCEPTED) {
                assertThat(redisTemplate.opsForZSet()
                        .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, offer.getId().toString())).isNull();
            }
        }
    }

    // --- Concurrency & Fixture Helpers ---

    private void runConcurrently(List<Callable<Void>> tasks) throws Exception {
        runWithPool(tasks.size(), tasks);
    }

    private void runWithPool(int poolSize, List<Callable<Void>> tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(poolSize);
        CountDownLatch ready = new CountDownLatch(Math.min(poolSize, tasks.size()));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>(tasks.size());

        try {
            for (Callable<Void> task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private Actor createRider(String email, int capacity) {
        return createRider(email, capacity, 0);
    }

    private Actor createRider(String email, int capacity, int activeOrders) {
        Actor actor = actorRepository.save(new Actor(
                Role.RIDER, "Rider-" + email, email, "$2a$10$hash", 12.9716, 77.5946));
        Rider rider = new Rider(actor.getId(), capacity);
        rider.setActiveOrders(activeOrders);
        riderRepository.saveAndFlush(rider);
        return actor;
    }

    private Order createReadyOrder() {
        return createOrderAt(OrderStatus.READY, restaurant.getLat(), restaurant.getLng());
    }

    private Order createOrderAt(OrderStatus targetStatus, double pickupLat, double pickupLng) {
        Order order = new Order(
                customer.getId(),
                restaurant.getId(),
                new BigDecimal("250.00"),
                "[{\"name\":\"Biryani\",\"quantity\":1,\"unit_price\":250.00}]",
                pickupLat,
                pickupLng,
                customer.getLat(),
                customer.getLng()
        );
        order.markPaymentSucceeded();
        Instant now = Instant.now();
        if (targetStatus == OrderStatus.ACCEPTED || targetStatus == OrderStatus.READY
                || targetStatus == OrderStatus.PICKED_UP || targetStatus == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.ACCEPTED, now);
        }
        if (targetStatus == OrderStatus.READY || targetStatus == OrderStatus.PICKED_UP
                || targetStatus == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.READY, now);
        }
        if (targetStatus == OrderStatus.PICKED_UP || targetStatus == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.PICKED_UP, now);
        }
        if (targetStatus == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.DELIVERED, now);
        }
        if (targetStatus == OrderStatus.CANCELLED) {
            order.transitionTo(OrderStatus.CANCELLED, now);
        }
        return orderRepository.saveAndFlush(order);
    }
}