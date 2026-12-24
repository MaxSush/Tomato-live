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
import com.tomato.live.dispatch.service.DispatchQueuePublisher;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.dispatch.service.DispatchStreamWorker;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.payments.repository.PaymentWebhookEventRepository;
import com.tomato.live.payments.service.WebhookSignatureVerifier;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DispatchIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ActorRepository actorRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private IdempotencyKeyRepository idempotencyKeyRepository;
    @Autowired private DispatchOfferRepository dispatchOfferRepository;
    @Autowired private PaymentWebhookEventRepository paymentWebhookEventRepository;
    @Autowired private LocationService locationService;
    @Autowired private DispatchService dispatchService;
    @Autowired private DispatchStreamWorker dispatchStreamWorker;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private JwtService jwtService;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private WebhookSignatureVerifier signatureVerifier;

    private Actor customer;
    private Actor restaurant;
    private String restaurantToken;

    @BeforeEach
    void setUp() {
        cleanState();

        customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha-dispatch@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Hub", "spice-dispatch@tomato.test", "$2a$10$hash", 12.9716, 77.5946));
        restaurantToken = jwtService.issueToken(restaurant.getId(), Role.RESTAURANT);
    }

    @AfterEach
    void tearDown() {
        cleanState();
    }

    private void cleanState() {
        dispatchOfferRepository.deleteAll();
        paymentWebhookEventRepository.deleteAll();
        idempotencyKeyRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        actorRepository.deleteAll();
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        dispatchStreamWorker.ensureConsumerGroup();
    }

    @Test
    void readyOrderIsDispatchedAsyncToNearestIdleOnlineRiderAndReturnedByOffersEndpoint() throws Exception {
        // Offline closer rider (in GEO, but online key deleted)
        Actor offlineRider = createRider("offline-r@tomato.test", 2, 0);
        locationService.updateLocation(offlineRider.getId(), 12.9717, 77.5946);
        redisTemplate.delete(locationService.onlineKey(offlineRider.getId().toString()));

        // Full closer rider (active_orders == capacity)
        Actor fullRider = createRider("full-r@tomato.test", 2, 2);
        locationService.updateLocation(fullRider.getId(), 12.9718, 77.5946);

        // Busy rider with spare capacity, closer than idle rider
        Actor busyRider = createRider("busy-r@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), 12.9719, 77.5946);

        // Nearest IDLE online rider (~0.25 km away)
        Actor nearestIdleRider = createRider("idle-near@tomato.test", 2, 0);
        locationService.updateLocation(nearestIdleRider.getId(), 12.9740, 77.5946);

        // Farther IDLE online rider (~1.0 km away)
        Actor fartherIdleRider = createRider("idle-far@tomato.test", 2, 0);
        locationService.updateLocation(fartherIdleRider.getId(), 12.9810, 77.5946);

        Order order = createAcceptedOrder();

        // Transition ACCEPTED -> READY via HTTP
        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "READY"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // Wait up to 3 seconds for async Redis Stream worker to create the PENDING offer
        DispatchOffer offer = awaitPendingOffer(order.getId(), Duration.ofSeconds(3));
        assertThat(offer.getRiderId()).isEqualTo(nearestIdleRider.getId());
        assertThat(offer.getStatus()).isEqualTo(OfferStatus.PENDING);
        assertThat(offer.getExpiresAt()).isAfter(Instant.now());

        // Verify deadline was registered in Redis ZSET dispatch:offer_deadlines
        Double deadlineScore = redisTemplate.opsForZSet()
                .score(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, offer.getId().toString());
        assertThat(deadlineScore).isNotNull();

        // Verify exact required JSON contract on GET /api/riders/:id/offers
        String nearestRiderToken = jwtService.issueToken(nearestIdleRider.getId(), Role.RIDER);
        mockMvc.perform(get("/api/riders/{id}/offers", nearestIdleRider.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + nearestRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(1)))
                .andExpect(jsonPath("$.offers[0].offer_id").value(offer.getId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(order.getId().toString()));

        // Other riders see empty offers list
        String fartherRiderToken = jwtService.issueToken(fartherIdleRider.getId(), Role.RIDER);
        mockMvc.perform(get("/api/riders/{id}/offers", fartherIdleRider.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + fartherRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(0)));
    }

    @Test
    void fallsBackToBusyRiderWithSpareCapacityWhenNoIdleRiderIsAvailableAndSkipsPreviouslyOffered() {
        Actor busyRiderWithRoom = createRider("busy-room@tomato.test", 2, 1);
        locationService.updateLocation(busyRiderWithRoom.getId(), 12.9730, 77.5946);

        Actor alreadyOfferedIdle = createRider("prev-offered@tomato.test", 2, 0);
        locationService.updateLocation(alreadyOfferedIdle.getId(), 12.9718, 77.5946);

        Order order = createReadyOrder();

        // Simulate an already-expired offer to alreadyOfferedIdle
        DispatchOffer expired = new DispatchOffer(order.getId(), alreadyOfferedIdle.getId(), Instant.now().minusSeconds(5));
        expired.setStatus(OfferStatus.EXPIRED);
        dispatchOfferRepository.saveAndFlush(expired);

        DispatchOffer newOffer = dispatchService.dispatchOrder(order.getId()).orElseThrow();
        assertThat(newOffer.getRiderId()).isEqualTo(busyRiderWithRoom.getId());
    }

    @Test
    void enforcesAuthAndOwnershipOnGetOffers() throws Exception {
        Actor riderA = createRider("auth-a@tomato.test", 2, 0);
        Actor riderB = createRider("auth-b@tomato.test", 2, 0);

        String riderAToken = jwtService.issueToken(riderA.getId(), Role.RIDER);
        String customerToken = jwtService.issueToken(customer.getId(), Role.CUSTOMER);
        String adminToken = jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);

        // Rider A cannot read Rider B's offers (403)
        mockMvc.perform(get("/api/riders/{id}/offers", riderB.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderAToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Customer cannot read rider offers (403)
        mockMvc.perform(get("/api/riders/{id}/offers", riderA.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isForbidden());

        // Admin can read any rider's offers (200)
        mockMvc.perform(get("/api/riders/{id}/offers", riderB.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(0)));

        // Unauthenticated returns 401 and malformed UUID returns 400
        mockMvc.perform(get("/api/riders/{id}/offers", riderA.getId()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/riders/not-a-uuid/offers")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_PARAMETER"));
    }

    @Test
    void expandsSearchRadiusToFindIdleRiderAndReturnsEmptyWhenNoRiderIsEligible() {
        // Closer busy rider inside 3 km ring
        Actor closeBusyRider = createRider("close-busy@tomato.test", 2, 1);
        locationService.updateLocation(closeBusyRider.getId(), 12.9720, 77.5946);

        // Idle rider ~7.6 km away (found only after expanding to 12 km ring)
        Actor farIdleRider = createRider("far-idle@tomato.test", 2, 0);
        locationService.updateLocation(farIdleRider.getId(), 13.0400, 77.5946);

        Order order = createReadyOrder();
        DispatchOffer offer = dispatchService.dispatchOrder(order.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(farIdleRider.getId());

        // Order when all riders are beyond 12 km returns Optional.empty()
        Order isolatedOrder = createReadyOrder();
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        dispatchStreamWorker.ensureConsumerGroup();

        Actor beyondRadiusRider = createRider("beyond@tomato.test", 2, 0);
        locationService.updateLocation(beyondRadiusRider.getId(), 13.2000, 77.5946); // ~25 km

        assertThat(dispatchService.dispatchOrder(isolatedOrder.getId())).isEmpty();
        assertThat(dispatchOfferRepository.findAll()).hasSize(1);
    }

    @Test
    void failedReadyTransitionDoesNotEnqueueOrCreateOffer() throws Exception {
        Actor idleRider = createRider("no-dispatch@tomato.test", 2, 0);
        locationService.updateLocation(idleRider.getId(), 12.9720, 77.5946);

        Order placedOrder = createPlacedOrder();

        mockMvc.perform(post("/api/orders/{id}/status", placedOrder.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "READY"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));

        Thread.sleep(150);
        assertThat(redisTemplate.opsForStream().size(DispatchQueuePublisher.DISPATCH_STREAM_KEY)).isZero();
        assertThat(dispatchOfferRepository.count()).isZero();
    }

    @Test
    void getOffersExcludesExpiredAndNonPendingOffersAndOrdersByCreatedAtAsc() throws Exception {
        Actor rider = createRider("filter-offers@tomato.test", 2, 0);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);

        Order order1 = createReadyOrder();
        Order order2 = createReadyOrder();
        Order order3 = createReadyOrder();
        Order order4 = createReadyOrder();
        Order order5 = createReadyOrder();

        DispatchOffer firstPending = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order1.getId(), rider.getId(), Instant.now().plusSeconds(30)));
        Thread.sleep(10);
        DispatchOffer secondPending = dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order2.getId(), rider.getId(), Instant.now().plusSeconds(30)));

        // Expired PENDING (expires_at <= now) must be excluded even before scanner marks EXPIRED
        dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order3.getId(), rider.getId(), Instant.now().minusSeconds(1)));

        DispatchOffer expired = new DispatchOffer(order4.getId(), rider.getId(), Instant.now().plusSeconds(30));
        expired.setStatus(OfferStatus.EXPIRED);
        dispatchOfferRepository.saveAndFlush(expired);

        DispatchOffer cancelled = new DispatchOffer(order5.getId(), rider.getId(), Instant.now().plusSeconds(30));
        cancelled.setStatus(OfferStatus.CANCELLED);
        dispatchOfferRepository.saveAndFlush(cancelled);

        mockMvc.perform(get("/api/riders/{id}/offers", rider.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(2)))
                .andExpect(jsonPath("$.offers[0].offer_id").value(firstPending.getId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(order1.getId().toString()))
                .andExpect(jsonPath("$.offers[1].offer_id").value(secondPending.getId().toString()))
                .andExpect(jsonPath("$.offers[1].order_id").value(order2.getId().toString()));
    }

    @Test
    void enforcesPartialUniqueIndexesAndSkipsSecondDispatchWhilePendingExists() {
        Actor riderA = createRider("uniq-a@tomato.test", 2, 0);
        Actor riderB = createRider("uniq-b@tomato.test", 2, 0);
        locationService.updateLocation(riderA.getId(), 12.9720, 77.5946);
        locationService.updateLocation(riderB.getId(), 12.9730, 77.5946);

        Order order = createReadyOrder();

        DispatchOffer firstOffer = dispatchService.dispatchOrder(order.getId()).orElseThrow();
        assertThat(dispatchService.dispatchOrder(order.getId())).isEmpty();

        // DB partial unique index blocks a second PENDING offer for the same order
        assertThatThrownBy(() -> dispatchOfferRepository.saveAndFlush(
                new DispatchOffer(order.getId(), riderB.getId(), Instant.now().plusSeconds(30))))
                .isInstanceOf(DataIntegrityViolationException.class);

        firstOffer.setStatus(OfferStatus.EXPIRED);
        dispatchOfferRepository.saveAndFlush(firstOffer);

        // Multiple historical EXPIRED offers are allowed, but only one ACCEPTED offer ever
        DispatchOffer accepted = new DispatchOffer(order.getId(), riderB.getId(), Instant.now().plusSeconds(30));
        accepted.setStatus(OfferStatus.ACCEPTED);
        dispatchOfferRepository.saveAndFlush(accepted);

        DispatchOffer secondAccepted = new DispatchOffer(order.getId(), riderA.getId(), Instant.now().plusSeconds(30));
        secondAccepted.setStatus(OfferStatus.ACCEPTED);
        assertThatThrownBy(() -> dispatchOfferRepository.saveAndFlush(secondAccepted))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void concurrentDispatchOrderCallsCreateAtMostOnePendingOffer() throws Exception {
        Actor rider = createRider("race-dispatch@tomato.test", 2, 0);
        locationService.updateLocation(rider.getId(), 12.9720, 77.5946);
        Order order = createReadyOrder();

        int threads = 4;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return dispatchService.dispatchOrder(order.getId()).isPresent();
                }));
            }

            ready.await();
            start.countDown();

            int createdCount = 0;
            for (Future<Boolean> future : futures) {
                if (Boolean.TRUE.equals(future.get())) {
                    createdCount++;
                }
            }

            assertThat(createdCount).isEqualTo(1);
            assertThat(dispatchOfferRepository.count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void recoversFromMissingConsumerGroupWhenMessagesExistInStream() throws Exception {
        // Wipe Redis so the stream & consumer group do not exist yet
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });

        Actor rider = createRider("nogroup@tomato.test", 2, 0);
        locationService.updateLocation(rider.getId(), 12.9720, 77.5946);
        Order order = createReadyOrder();

        redisTemplate.opsForStream().add(
                StreamRecords.string(Map.of(DispatchQueuePublisher.FIELD_ORDER_ID, order.getId().toString()))
                        .withStreamKey(DispatchQueuePublisher.DISPATCH_STREAM_KEY)
        );

        DispatchOffer offer = awaitPendingOffer(order.getId(), Duration.ofSeconds(3));
        assertThat(offer.getRiderId()).isEqualTo(rider.getId());
    }

    @Test
    void skipsNonDispatchableOrdersAndOrphanedRedisGeoMembers() {
        assertThat(dispatchService.dispatchOrder(UUID.randomUUID())).isEmpty();

        Order placed = createPlacedOrder();
        assertThat(dispatchService.dispatchOrder(placed.getId())).isEmpty();

        Order accepted = createAcceptedOrder();
        assertThat(dispatchService.dispatchOrder(accepted.getId())).isEmpty();

        Order cancelled = createPlacedOrder();
        cancelled.transitionTo(OrderStatus.CANCELLED, Instant.now());
        orderRepository.save(cancelled);
        assertThat(dispatchService.dispatchOrder(cancelled.getId())).isEmpty();

        Actor validRider = createRider("valid-db@tomato.test", 2, 0);
        locationService.updateLocation(validRider.getId(), 12.9740, 77.5946);
        // Orphaned Redis rider (not present in Postgres riders table) closer than validRider
        locationService.updateLocation(UUID.randomUUID(), 12.9717, 77.5946);

        Order alreadyAssigned = createReadyOrder();
        alreadyAssigned.assignRider(validRider.getId());
        orderRepository.save(alreadyAssigned);
        assertThat(dispatchService.dispatchOrder(alreadyAssigned.getId())).isEmpty();

        Order readyOrder = createReadyOrder();
        DispatchOffer offer = dispatchService.dispatchOrder(readyOrder.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(validRider.getId());
    }

    @Test
    void dispatchesMultipleReadyOrdersAndHandlesPoisonMessageWithoutStallingBatch() throws Exception {
        Actor rider = createRider("batch@tomato.test", 2, 0);
        locationService.updateLocation(rider.getId(), 12.9720, 77.5946);

        // Poison / unrelated stream entries ahead of valid orders
        redisTemplate.opsForStream().add(
                StreamRecords.string(Map.of(DispatchQueuePublisher.FIELD_ORDER_ID, "not-a-uuid"))
                        .withStreamKey(DispatchQueuePublisher.DISPATCH_STREAM_KEY)
        );
        redisTemplate.opsForStream().add(
                StreamRecords.string(Map.of("unrelated", "value"))
                        .withStreamKey(DispatchQueuePublisher.DISPATCH_STREAM_KEY)
        );

        List<Order> orders = List.of(createAcceptedOrder(), createAcceptedOrder(), createAcceptedOrder());
        for (Order order : orders) {
            mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"status": "READY"}
                                    """))
                    .andExpect(status().isOk());
        }

        for (Order order : orders) {
            DispatchOffer offer = awaitPendingOffer(order.getId(), Duration.ofSeconds(3));
            assertThat(offer.getRiderId()).isEqualTo(rider.getId());
        }
    }

    @Test
    void endToEndOrderPaymentStatusAndAsyncDispatchFlow() throws Exception {
        Actor rider = createRider("e2e-rider@tomato.test", 2, 0);
        locationService.updateLocation(rider.getId(), 12.9720, 77.5946);

        String customerToken = jwtService.issueToken(customer.getId(), Role.CUSTOMER);
        String riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);

        String createBody = """
                {
                  "restaurant_id": "%s",
                  "items": [
                    {"name": "Paneer Tikka", "quantity": 2, "unit_price": 125.00}
                  ],
                  "dropoff_lat": 12.9750,
                  "dropoff_lng": 77.5980
                }
                """.formatted(restaurant.getId());

        String orderJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "e2e-order-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId = jsonMapper.readValue(orderJson, OrderResponse.class).id();

        // Unpaid ACCEPTED is rejected (409)
        mockMvc.perform(post("/api/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("PAYMENT_NOT_SUCCEEDED"));

        // Signed payment.succeeded webhook unlocks ACCEPTED
        String webhookBody = """
                {
                  "id": "evt_e2e_001",
                  "type": "payment.succeeded",
                  "data": {"order_id": "%s", "amount": 250.00}
                }
                """.formatted(orderId);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = "t=" + ts + ",v1=" + signatureVerifier.computeHmacHex(ts, webhookBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "READY"}
                                """))
                .andExpect(status().isOk());

        DispatchOffer offer = awaitPendingOffer(orderId, Duration.ofSeconds(3));
        mockMvc.perform(get("/api/riders/{id}/offers", rider.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(1)))
                .andExpect(jsonPath("$.offers[0].offer_id").value(offer.getId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()));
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

    private Order createPlacedOrder() {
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
        return orderRepository.save(order);
    }

    private Order createAcceptedOrder() {
        Order order = createPlacedOrder();
        order.transitionTo(OrderStatus.ACCEPTED, Instant.now());
        return orderRepository.save(order);
    }

    private Order createReadyOrder() {
        Order order = createAcceptedOrder();
        order.transitionTo(OrderStatus.READY, Instant.now());
        return orderRepository.save(order);
    }

    private DispatchOffer awaitPendingOffer(UUID orderId, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            List<DispatchOffer> all = dispatchOfferRepository.findAll();
            for (DispatchOffer offer : all) {
                if (offer.getOrderId().equals(orderId) && offer.getStatus() == OfferStatus.PENDING) {
                    return offer;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for async PENDING offer for order " + orderId);
    }
}