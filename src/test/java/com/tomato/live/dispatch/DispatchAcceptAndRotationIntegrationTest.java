package com.tomato.live.dispatch;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.dispatch.entity.DispatchOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DispatchOfferRepository;
import com.tomato.live.dispatch.service.ActiveOrderCache;
import com.tomato.live.dispatch.service.DispatchOfferService;
import com.tomato.live.dispatch.service.DispatchQueuePublisher;
import com.tomato.live.dispatch.service.DispatchSafetyNetSweeper;
import com.tomato.live.dispatch.service.DispatchStreamWorker;
import com.tomato.live.dispatch.service.DispatchTimeoutScanner;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DispatchAcceptAndRotationIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ActorRepository actorRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private IdempotencyKeyRepository idempotencyKeyRepository;
    @Autowired private DispatchOfferRepository dispatchOfferRepository;
    @Autowired private DispatchOfferService dispatchOfferService;
    @Autowired private LocationService locationService;
    @Autowired private DispatchQueuePublisher dispatchQueuePublisher;
    @Autowired private DispatchStreamWorker dispatchStreamWorker;
    @Autowired private DispatchTimeoutScanner dispatchTimeoutScanner;
    @Autowired private DispatchSafetyNetSweeper dispatchSafetyNetSweeper;
    @Autowired private ActiveOrderCache activeOrderCache;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private JwtService jwtService;

    private Actor customer;
    private Actor restaurant;
    private String customerToken;

    @BeforeEach
    void setUp() {
        cleanState();
        customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha-f10@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Hub", "spice-f10@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
        customerToken = jwtService.issueToken(customer.getId(), Role.CUSTOMER);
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
        flushRedis();
        dispatchStreamWorker.ensureConsumerGroup();
    }

    private void flushRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @Test
    void atomicAcceptAssignsOrderUpdatesRedisActiveSetAndCleansUpOnDelivered() throws Exception {
        Actor rider = createRider("accept-r1@tomato.test", 2, 0);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);
        Order order = createReadyOrder();

        DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30)));
        dispatchQueuePublisher.registerOfferDeadline(offer.getId(), offer.getExpiresAt());

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer_id").value(offer.getId().toString()))
                .andExpect(jsonPath("$.order_id").value(order.getId().toString()))
                .andExpect(jsonPath("$.rider_id").value(rider.getId().toString()))
                .andExpect(jsonPath("$.offer_status").value("ACCEPTED"))
                .andExpect(jsonPath("$.order_status").value("READY"))
                .andExpect(jsonPath("$.active_orders").value(1))
                .andExpect(jsonPath("$.capacity").value(2));

        // Verify Postgres state
        Order assigned = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(assigned.getRiderId()).isEqualTo(rider.getId());
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);

        // Verify Redis active set + route cache + deadline removal
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(order.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(order.getId())).containsEntry("status", "READY");
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, offer.getId().toString())).isNull();

        // PICKED_UP updates cached route status
        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "PICKED_UP"}
                                """))
                .andExpect(status().isOk());
        assertThat(activeOrderCache.getOrderRoute(order.getId())).containsEntry("status", "PICKED_UP");

        // DELIVERED releases Postgres capacity AND clears Redis active set + route cache
        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "DELIVERED"}
                                """))
                .andExpect(status().isOk());

        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isZero();
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(order.getId())).isEmpty();
    }

    @Test
    void expiredOfferRotatesViaZsetScannerToNextNearestRider() throws Exception {
        Actor rider1 = createRider("rot-r1@tomato.test", 2, 0);
        Actor rider2 = createRider("rot-r2@tomato.test", 2, 0);
        locationService.updateLocation(rider1.getId(), 12.9718, 77.5946);
        locationService.updateLocation(rider2.getId(), 12.9735, 77.5946);

        Order order = createReadyOrder();

        // Seed an already-timed-out PENDING offer for rider1 with its ZSET deadline in the past
        Instant past = Instant.now().minusSeconds(1);
        DispatchOffer offer1 = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider1.getId(), past));
        dispatchQueuePublisher.registerOfferDeadline(offer1.getId(), past);

        dispatchTimeoutScanner.scanExpiredOffers();

        // Offer 1 flipped to EXPIRED and Offer 2 created asynchronously for rider2
        assertThat(dispatchOfferRepository.findById(offer1.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.EXPIRED);

        DispatchOffer offer2 = awaitPendingOfferForRider(order.getId(), rider2.getId(), Duration.ofSeconds(3));
        assertThat(offer2.getId()).isNotEqualTo(offer1.getId());
    }

    @Test
    void latePostTimeoutAcceptIsRejectedWith409EvenBeforeScannerRunsAndRotatesToRider2() throws Exception {
        Actor rider1 = createRider("late-r1@tomato.test", 2, 0);
        Actor rider2 = createRider("late-r2@tomato.test", 2, 0);
        locationService.updateLocation(rider1.getId(), 12.9718, 77.5946);
        locationService.updateLocation(rider2.getId(), 12.9735, 77.5946);

        Order order = createReadyOrder();

        // Offer expired 200ms ago, NOT in Redis ZSET (simulates scanner hasn't processed it yet)
        DispatchOffer lateOffer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider1.getId(), Instant.now().minusMillis(200)));

        String rider1Token = jwtService.issueToken(rider1.getId(), Role.RIDER);
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider1.getId(), lateOffer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("OFFER_EXPIRED"));

        // Confirm EXPIRED was actually committed (not rolled back by 409) and rider1 was not assigned
        assertThat(dispatchOfferRepository.findById(lateOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.EXPIRED);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getRiderId()).isNull();
        assertThat(riderRepository.findById(rider1.getId()).orElseThrow().getActiveOrders()).isZero();

        // Order automatically rotated to rider2
        awaitPendingOfferForRider(order.getId(), rider2.getId(), Duration.ofSeconds(3));
    }

    @Test
    void postgresSafetyNetSweeperRecoversStrandedOrderAndRehydratesActiveCacheAfterRedisFlush() throws Exception {
        Actor rider1 = createRider("sweep-r1@tomato.test", 2, 0);
        Actor rider2 = createRider("sweep-r2@tomato.test", 2, 1);

        // Order A: READY with an expired offer (will be stranded when Redis is flushed)
        Order strandedOrder = createReadyOrder();
        dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(strandedOrder.getId(), rider1.getId(), Instant.now().minusSeconds(2)));

        // Order B: already assigned to rider2 in Postgres
        Order assignedOrder = createReadyOrder();
        assignedOrder.setRiderId(rider2.getId());
        orderRepository.saveAndFlush(assignedOrder);

        // Simulate complete Redis restart/flush
        flushRedis();
        dispatchStreamWorker.ensureConsumerGroup();
        locationService.updateLocation(rider1.getId(), 12.9718, 77.5946);
        locationService.updateLocation(rider2.getId(), 12.9730, 77.5946);

        assertThat(activeOrderCache.getActiveOrderIds(rider2.getId())).isEmpty();

        // Trigger 10s Postgres safety-net sweeper
        dispatchSafetyNetSweeper.sweep();

        // Stranded order expired rider1's offer and rotated to rider2 (who has capacity 1/2)
        awaitPendingOfferForRider(strandedOrder.getId(), rider2.getId(), Duration.ofSeconds(3));

        // Active order cache was rehydrated for rider2's already-assigned order
        assertThat(activeOrderCache.getActiveOrderIds(rider2.getId()))
                .contains(assignedOrder.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(assignedOrder.getId()))
                .containsEntry("status", "READY");
    }

    @Test
    void cancellingReadyOrderCancelsPendingOfferAndBlocksAccept() throws Exception {
        Actor rider = createRider("cancel-r1@tomato.test", 2, 0);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);
        Order order = createReadyOrder();

        DispatchOffer pendingOffer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30)));
        dispatchQueuePublisher.registerOfferDeadline(pendingOffer.getId(), pendingOffer.getExpiresAt());

        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "CANCELLED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(dispatchOfferRepository.findById(pendingOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.CANCELLED);

        // Rider no longer sees dead offer on GET /offers
        mockMvc.perform(get("/api/riders/{id}/offers", rider.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(0)));

        // Accepting cancelled offer returns 409
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), pendingOffer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("OFFER_NOT_PENDING"));
    }

    @Test
    void enforcesCapacityLimitAndCrossRiderAuthorizationOnAccept() throws Exception {
        Actor fullRider = createRider("full-accept@tomato.test", 2, 2);
        Actor otherRider = createRider("other-accept@tomato.test", 2, 0);
        Order order = createReadyOrder();

        DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), fullRider.getId(), Instant.now().plusSeconds(30)));

        // Cross-rider accept rejected with 403
        String otherRiderToken = jwtService.issueToken(otherRider.getId(), Role.RIDER);
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", fullRider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherRiderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Full rider accept rejected with 409 RIDER_CAPACITY_EXCEEDED
        String fullRiderToken = jwtService.issueToken(fullRider.getId(), Role.RIDER);
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", fullRider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + fullRiderToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("RIDER_CAPACITY_EXCEEDED"));
    }

    @Test
    void cancellingAssignedReadyOrderFreesRiderCapacityRemovesActiveCacheAndBlocksRehydrate() throws Exception {
        Actor rider = createRider("cancel-assigned@tomato.test", 2, 0);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);
        Order order = createReadyOrder();

        DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30)));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());

        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(order.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(order.getId())).containsEntry("status", "READY");

        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "CANCELLED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isZero();
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(order.getId())).isEmpty();

        dispatchSafetyNetSweeper.rehydrateActiveOrderCache();
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(order.getId())).isEmpty();
    }

    @Test
    void capacityTwoAllowsTwoConcurrentActiveOrdersRejectsThirdAndReleasesOneOnPartialDelivery() throws Exception {
        Actor rider = createRider("cap2-multi@tomato.test", 2, 0);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);

        Order order1 = createReadyOrder();
        Order order2 = createReadyOrder();
        Order order3 = createReadyOrder();

        Instant deadline = Instant.now().plusSeconds(30);
        DispatchOffer offer1 = dispatchOfferRepository.saveAndFlush(new DispatchOffer(order1.getId(), rider.getId(), deadline));
        DispatchOffer offer2 = dispatchOfferRepository.saveAndFlush(new DispatchOffer(order2.getId(), rider.getId(), deadline));
        DispatchOffer offer3 = dispatchOfferRepository.saveAndFlush(new DispatchOffer(order3.getId(), rider.getId(), deadline));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer1.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_orders").value(1))
                .andExpect(jsonPath("$.capacity").value(2));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer2.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_orders").value(2))
                .andExpect(jsonPath("$.capacity").value(2));

        assertThat(activeOrderCache.getActiveOrderIds(rider.getId()))
                .containsExactlyInAnyOrder(order1.getId().toString(), order2.getId().toString());

        // 3rd order rejected while at capacity 2/2; order3 & offer3 stay untouched
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer3.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("RIDER_CAPACITY_EXCEEDED"));

        assertThat(orderRepository.findById(order3.getId()).orElseThrow().getRiderId()).isNull();
        assertThat(dispatchOfferRepository.findById(offer3.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.PENDING);

        // Deliver order1 -> releases 1 slot while keeping order2 active in Postgres + Redis
        mockMvc.perform(post("/api/orders/{id}/status", order1.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "PICKED_UP"}
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/{id}/status", order1.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "DELIVERED"}
                                """))
                .andExpect(status().isOk());

        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(order2.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(order1.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(order2.getId())).containsEntry("status", "READY");

        // Now offer3 can be accepted into the freed slot
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer3.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_orders").value(2));

        assertThat(activeOrderCache.getActiveOrderIds(rider.getId()))
                .containsExactlyInAnyOrder(order2.getId().toString(), order3.getId().toString());
    }

    @Test
    void rollbackSafetyLeavesRedisUntouchedWhenAcceptOrStatusUpdateFails() throws Exception {
        Actor rider1 = createRider("rb-r1@tomato.test", 2, 0);
        Actor rider2 = createRider("rb-r2@tomato.test", 2, 0);
        String rider1Token = jwtService.issueToken(rider1.getId(), Role.RIDER);
        String rider2Token = jwtService.issueToken(rider2.getId(), Role.RIDER);

        // 1. ORDER_NOT_READY rollback keeps ZSET deadline and leaves active_orders empty
        Order placedOrder = createOrderWithStatus(OrderStatus.PLACED);
        DispatchOffer notReadyOffer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(placedOrder.getId(), rider1.getId(), Instant.now().plusSeconds(30)));
        dispatchQueuePublisher.registerOfferDeadline(notReadyOffer.getId(), notReadyOffer.getExpiresAt());

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider1.getId(), notReadyOffer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("ORDER_NOT_READY"));

        assertThat(riderRepository.findById(rider1.getId()).orElseThrow().getActiveOrders()).isZero();
        assertThat(dispatchOfferRepository.findById(notReadyOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.PENDING);
        assertThat(activeOrderCache.getActiveOrderIds(rider1.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(placedOrder.getId())).isEmpty();
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, notReadyOffer.getId().toString())).isNotNull();

        // 2. ORDER_ALREADY_ASSIGNED rollback leaves rider2 cache empty and rider1 assignment intact
        Order assignedOrder = createReadyOrder();
        assignedOrder.setRiderId(rider1.getId());
        assignedOrder = orderRepository.saveAndFlush(assignedOrder);
        activeOrderCache.addActiveOrder(rider1.getId(), assignedOrder);

        DispatchOffer duplicateOffer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(assignedOrder.getId(), rider2.getId(), Instant.now().plusSeconds(30)));
        dispatchQueuePublisher.registerOfferDeadline(duplicateOffer.getId(), duplicateOffer.getExpiresAt());

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider2.getId(), duplicateOffer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider2Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("ORDER_ALREADY_ASSIGNED"));

        assertThat(riderRepository.findById(rider2.getId()).orElseThrow().getActiveOrders()).isZero();
        assertThat(activeOrderCache.getActiveOrderIds(rider2.getId())).isEmpty();
        assertThat(orderRepository.findById(assignedOrder.getId()).orElseThrow().getRiderId())
                .isEqualTo(rider1.getId());
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, duplicateOffer.getId().toString())).isNotNull();

        // 3. Invalid order status transition rollback (READY -> DELIVERED) preserves cached READY route
        mockMvc.perform(post("/api/orders/{id}/status", assignedOrder.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "DELIVERED"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));

        assertThat(orderRepository.findById(assignedOrder.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.READY);
        assertThat(activeOrderCache.getActiveOrderIds(rider1.getId()))
                .containsExactly(assignedOrder.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(assignedOrder.getId())).containsEntry("status", "READY");
    }

    @Test
    void expiredOfferWithNoOtherOnlineRidersRemainsReadyAndRecoversWhenRiderJoinsForSweeper() throws Exception {
        Actor rider1 = createRider("empty-rot-r1@tomato.test", 2, 0);
        locationService.updateLocation(rider1.getId(), 12.9718, 77.5946);
        Order order = createReadyOrder();

        Instant past = Instant.now().minusSeconds(1);
        DispatchOffer offer1 = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider1.getId(), past));
        dispatchQueuePublisher.registerOfferDeadline(offer1.getId(), past);

        dispatchTimeoutScanner.scanExpiredOffers();

        assertThat(dispatchOfferRepository.findById(offer1.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.EXPIRED);
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, offer1.getId().toString())).isNull();

        // Allow async stream worker poll (100ms interval) to complete its empty-candidate pass
        Thread.sleep(300);

        Order reloaded = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.READY);
        assertThat(reloaded.getRiderId()).isNull();
        assertThat(dispatchOfferRepository.existsByOrderIdAndStatus(order.getId(), OfferStatus.PENDING)).isFalse();

        // New rider comes online; 10s safety-net sweeper re-queues stranded order and assigns offer2
        Actor rider2 = createRider("empty-rot-r2@tomato.test", 2, 0);
        locationService.updateLocation(rider2.getId(), 12.9735, 77.5946);
        dispatchSafetyNetSweeper.sweep();

        DispatchOffer offer2 = awaitPendingOfferForRider(order.getId(), rider2.getId(), Duration.ofSeconds(3));
        assertThat(offer2.getId()).isNotEqualTo(offer1.getId());
    }

    @Test
    void concurrentAcceptAttemptsAssignExactlyOneAndRejectDuplicateWith409() throws Exception {
        Actor rider = createRider("race-r1@tomato.test", 2, 0);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);
        Order order = createReadyOrder();

        DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30)));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> attemptAccept = () -> {
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            return mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = executor.submit(attemptAccept);
            Future<Integer> second = executor.submit(attemptAccept);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> statuses = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            executor.shutdownNow();
        }

        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getRiderId()).isEqualTo(rider.getId());
        assertThat(dispatchOfferRepository.findById(offer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.ACCEPTED);
        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(order.getId().toString());
    }

    @Test
    void enforcesAuth404InvalidUuidAndAdminAcceptOnOfferEndpoint() throws Exception {
        Actor rider = createRider("auth-r1@tomato.test", 2, 0);
        Actor admin = actorRepository.save(new Actor(
                Role.ADMIN, "Ops Admin", "admin-f10@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
        String adminToken = jwtService.issueToken(admin.getId(), Role.ADMIN);

        Order order = createReadyOrder();
        DispatchOffer offer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), rider.getId(), Instant.now().plusSeconds(30)));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("OFFER_NOT_FOUND"));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), "not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_PARAMETER"));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer_status").value("ACCEPTED"))
                .andExpect(jsonPath("$.active_orders").value(1));

        assertThat(activeOrderCache.getActiveOrderIds(rider.getId())).containsExactly(order.getId().toString());
    }

    @Test
    void scannerPrunesStaleZsetEntriesAndSweeperRehydratesPickedUpExcludingTerminalOrders() throws Exception {
        Actor rider1 = createRider("stale-r1@tomato.test", 2, 0);
        Actor rider2 = createRider("stale-r2@tomato.test", 2, 0);
        locationService.updateLocation(rider1.getId(), 12.9718, 77.5946);
        locationService.updateLocation(rider2.getId(), 12.9735, 77.5946);

        Instant past = Instant.now().minusSeconds(2);
        Order acceptedOrder = createReadyOrder();
        DispatchOffer acceptedOffer = new DispatchOffer(acceptedOrder.getId(), rider1.getId(), past);
        acceptedOffer.setStatus(OfferStatus.ACCEPTED);
        acceptedOffer = dispatchOfferRepository.saveAndFlush(acceptedOffer);

        Order rotatableOrder = createReadyOrder();
        DispatchOffer expiredOffer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(rotatableOrder.getId(), rider1.getId(), past));

        String poisonMember = "not-a-valid-uuid";
        redisTemplate.opsForZSet().add(
                DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY,
                poisonMember,
                past.minusSeconds(10).toEpochMilli()
        );
        UUID missingOfferId = UUID.randomUUID();
        dispatchQueuePublisher.registerOfferDeadline(missingOfferId, past);
        dispatchQueuePublisher.registerOfferDeadline(acceptedOffer.getId(), past);
        dispatchQueuePublisher.registerOfferDeadline(expiredOffer.getId(), past);

        dispatchTimeoutScanner.scanExpiredOffers();

        awaitPendingOfferForRider(rotatableOrder.getId(), rider2.getId(), Duration.ofSeconds(3));

        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, poisonMember)).isNull();
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, missingOfferId.toString())).isNull();
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, acceptedOffer.getId().toString())).isNull();
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, expiredOffer.getId().toString())).isNull();
        assertThat(dispatchOfferRepository.findById(acceptedOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.ACCEPTED);

        // Verify sweeper rehydrates PICKED_UP orders while excluding DELIVERED and CANCELLED orders
        Order pickedUpOrder = createOrderWithStatus(OrderStatus.PICKED_UP);
        pickedUpOrder.setRiderId(rider1.getId());
        pickedUpOrder = orderRepository.saveAndFlush(pickedUpOrder);

        Order deliveredOrder = createOrderWithStatus(OrderStatus.DELIVERED);
        deliveredOrder.setRiderId(rider1.getId());
        deliveredOrder = orderRepository.saveAndFlush(deliveredOrder);

        Order cancelledOrder = createOrderWithStatus(OrderStatus.CANCELLED);
        cancelledOrder.setRiderId(rider1.getId());
        cancelledOrder = orderRepository.saveAndFlush(cancelledOrder);

        flushRedis();
        dispatchStreamWorker.ensureConsumerGroup();
        dispatchSafetyNetSweeper.rehydrateActiveOrderCache();

        assertThat(activeOrderCache.getActiveOrderIds(rider1.getId()))
                .containsExactly(pickedUpOrder.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(pickedUpOrder.getId())).containsEntry("status", "PICKED_UP");
        assertThat(activeOrderCache.getOrderRoute(deliveredOrder.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(cancelledOrder.getId())).isEmpty();
    }

    @Test
    void activeOrderCacheEnforcesTombstoneSuppressionMonotonicStatusAndPickedUpRecovery() throws Exception {
        Actor rider1 = createRider("cache-mono-1@tomato.test", 2, 0);
        Actor rider2 = createRider("cache-mono-2@tomato.test", 2, 0);
        String rider1Token = jwtService.issueToken(rider1.getId(), Role.RIDER);
        String rider2Token = jwtService.issueToken(rider2.getId(), Role.RIDER);

        Order order1 = createReadyOrder();
        DispatchOffer offer1 = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order1.getId(), rider1.getId(), Instant.now().plusSeconds(30)));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider1.getId(), offer1.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token))
                .andExpect(status().isOk());

        // Capture a stale READY snapshot before advancing order1 to PICKED_UP
        Order staleReadySnapshot = orderRepository.findById(order1.getId()).orElseThrow();
        assertThat(staleReadySnapshot.getStatus()).isEqualTo(OrderStatus.READY);

        mockMvc.perform(post("/api/orders/{id}/status", order1.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "PICKED_UP"}
                                """))
                .andExpect(status().isOk());
        assertThat(activeOrderCache.getOrderRoute(order1.getId())).containsEntry("status", "PICKED_UP");

        // Monotonic Lua guard: stale READY rehydrate snapshot must not downgrade PICKED_UP back to READY
        activeOrderCache.rehydrateActiveOrder(rider1.getId(), staleReadySnapshot);
        assertThat(activeOrderCache.getOrderRoute(order1.getId())).containsEntry("status", "PICKED_UP");

        // Accept order2 for rider2, simulate cold cache / Redis wipe, then transition to PICKED_UP -> restores full hash
        Order order2 = createReadyOrder();
        DispatchOffer offer2 = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order2.getId(), rider2.getId(), Instant.now().plusSeconds(30)));

        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider2.getId(), offer2.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider2Token))
                .andExpect(status().isOk());

        flushRedis();
        dispatchStreamWorker.ensureConsumerGroup();

        mockMvc.perform(post("/api/orders/{id}/status", order2.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "PICKED_UP"}
                                """))
                .andExpect(status().isOk());

        assertThat(activeOrderCache.getActiveOrderIds(rider2.getId())).containsExactly(order2.getId().toString());
        assertThat(activeOrderCache.getOrderRoute(order2.getId()))
                .containsEntry("status", "PICKED_UP")
                .containsKeys("pickup_lat", "pickup_lng", "dropoff_lat", "dropoff_lng");

        // Capture snapshot before DELIVERED to simulate delayed afterCommit / stale sweeper upserts
        Order stalePickedUpSnapshot = orderRepository.findById(order2.getId()).orElseThrow();

        mockMvc.perform(post("/api/orders/{id}/status", order2.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "DELIVERED"}
                                """))
                .andExpect(status().isOk());

        assertThat(redisTemplate.hasKey(ActiveOrderCache.orderClosedKey(order2.getId()))).isTrue();
        activeOrderCache.addActiveOrder(rider2.getId(), stalePickedUpSnapshot);
        activeOrderCache.rehydrateActiveOrder(rider2.getId(), stalePickedUpSnapshot);
        dispatchSafetyNetSweeper.rehydrateActiveOrderCache();

        assertThat(activeOrderCache.getActiveOrderIds(rider2.getId())).isEmpty();
        assertThat(activeOrderCache.getOrderRoute(order2.getId())).isEmpty();
        assertThat(activeOrderCache.getActiveOrderIds(rider1.getId())).containsExactly(order1.getId().toString());
    }

    @Test
    void expireOfferIfTimedOutGuardsFutureAndAlreadyAcceptedOffersDeterministically() {
        Actor rider = createRider("exp-guard@tomato.test", 2, 0);

        Order futureOrder = createReadyOrder();
        DispatchOffer futureOffer = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(futureOrder.getId(), rider.getId(), Instant.now().plusSeconds(30)));
        dispatchQueuePublisher.registerOfferDeadline(futureOffer.getId(), futureOffer.getExpiresAt());

        assertThat(dispatchOfferService.expireOfferIfTimedOut(futureOffer.getId())).isFalse();
        assertThat(dispatchOfferRepository.findById(futureOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.PENDING);
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, futureOffer.getId().toString())).isNotNull();

        Order acceptedOrder = createReadyOrder();
        acceptedOrder.setRiderId(rider.getId());
        acceptedOrder = orderRepository.saveAndFlush(acceptedOrder);

        DispatchOffer acceptedOffer = new DispatchOffer(acceptedOrder.getId(), rider.getId(), Instant.now().minusSeconds(5));
        acceptedOffer.setStatus(OfferStatus.ACCEPTED);
        acceptedOffer = dispatchOfferRepository.saveAndFlush(acceptedOffer);
        dispatchQueuePublisher.registerOfferDeadline(acceptedOffer.getId(), acceptedOffer.getExpiresAt());

        assertThat(dispatchOfferService.expireOfferIfTimedOut(acceptedOffer.getId())).isFalse();
        assertThat(dispatchOfferRepository.findById(acceptedOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.ACCEPTED);
        assertThat(redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, acceptedOffer.getId().toString())).isNull();
    }

    // --- Helper methods ---

    private Actor createRider(String email, int capacity, int activeOrders) {
        Actor actor = actorRepository.save(new Actor(
                Role.RIDER, "Rider-" + email, email, "$2a$10$hash", 12.9716, 77.5946));
        Rider rider = new Rider(actor.getId(), capacity);
        rider.setActiveOrders(activeOrders);
        riderRepository.save(rider);
        return actor;
    }

    private Order createReadyOrder() {
        return createOrderWithStatus(OrderStatus.READY);
    }

    private Order createOrderWithStatus(OrderStatus targetStatus) {
        Order order = new Order(
                customer.getId(),
                restaurant.getId(),
                new BigDecimal("250.00"),
                "[{\"name\":\"Biryani\",\"quantity\":1,\"unit_price\":250.00}]",
                restaurant.getLat(),
                restaurant.getLng(),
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

    private DispatchOffer awaitPendingOfferForRider(UUID orderId, UUID expectedRiderId, Duration timeout)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            List<DispatchOffer> all = dispatchOfferRepository.findAll();
            for (DispatchOffer offer : all) {
                if (offer.getOrderId().equals(orderId)
                        && offer.getRiderId().equals(expectedRiderId)
                        && offer.getStatus() == OfferStatus.PENDING) {
                    return offer;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError(
                "Timed out waiting for PENDING offer on order " + orderId + " for rider " + expectedRiderId);
    }
}