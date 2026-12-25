package com.tomato.live.tracking;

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
import com.tomato.live.dispatch.service.DispatchStreamWorker;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.payments.repository.PaymentWebhookEventRepository;
import com.tomato.live.support.AbstractIntegrationTest;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.TrackingPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrackingIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private ActorRepository actorRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private IdempotencyKeyRepository idempotencyKeyRepository;
    @Autowired private PaymentWebhookEventRepository paymentWebhookEventRepository;
    @Autowired private DispatchOfferRepository dispatchOfferRepository;
    @Autowired private DispatchStreamWorker dispatchStreamWorker;
    @Autowired private LocationService locationService;
    @Autowired private TrackingPublisher trackingPublisher;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private JwtService jwtService;

    @Value("${app.payments.webhook-secret:whsec_aiopen_r2_test}")
    private String webhookSecret;

    private Actor restaurant;
    private Actor rider;

    private String customerToken;
    private String otherCustomerToken;
    private String restaurantToken;
    private String riderToken;

    @BeforeEach
    void setUp() {
        cleanState();

        // Restaurant at (12.9750, 77.5946), Customer at (12.9950, 77.5946) (~2.22 km north)
        Actor customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha-track@tomato.test", "$2a$10$hash", 12.9950, 77.5946));
        Actor otherCustomer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Kiran", "kiran-track@tomato.test", "$2a$10$hash", 12.9960, 77.5946));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Hub", "spice-track@tomato.test", "$2a$10$hash", 12.9750, 77.5946));
        rider = actorRepository.save(new Actor(
                Role.RIDER, "Ravi", "ravi-track@tomato.test", "$2a$10$hash", 12.9650, 77.5946));
        riderRepository.save(new Rider(rider.getId(), 2));

        customerToken = jwtService.issueToken(customer.getId(), Role.CUSTOMER);
        otherCustomerToken = jwtService.issueToken(otherCustomer.getId(), Role.CUSTOMER);
        restaurantToken = jwtService.issueToken(restaurant.getId(), Role.RESTAURANT);
        riderToken = jwtService.issueToken(rider.getId(), Role.RIDER);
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
    void streamsOrderedLiveEventsAndDecreasingEtaFromPlacedToDelivered() throws Exception {
        // Place rider ~1.1 km south of restaurant so dispatch finds them online
        locationService.updateLocation(rider.getId(), 12.9650, 77.5946);

        // 1. Create order (PLACED)
        String createBody = """
                {
                  "restaurant_id": "%s",
                  "items": [{"name": "Masala Dosa", "quantity": 2, "unit_price": 125.00}],
                  "dropoff_lat": 12.9950,
                  "dropoff_lng": 77.5946
                }
                """.formatted(restaurant.getId());

        String createResponse = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "track-e2e-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        UUID orderId = UUID.fromString(jsonMapper.readTree(createResponse).get("id").asString());

        // 2. Customer subscribes to SSE stream right after PLACED
        MvcResult sseMvcResult = mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();

        // 3. Payment succeeds via signed webhook -> Restaurant accepts -> Marks READY
        sendSignedPaymentWebhook(orderId, "250.00");
        postOrderStatus(orderId, "ACCEPTED", restaurantToken);
        postOrderStatus(orderId, "READY", restaurantToken);

        // 4. Wait for async dispatch offer & rider accepts
        DispatchOffer offer = awaitPendingOffer(orderId, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());

        // 5. Rider moves closer to restaurant (READY stage GPS pings)
        postLocation(rider.getId(), riderToken, 12.9700, 77.5946);
        postLocation(rider.getId(), riderToken, 12.9740, 77.5946);

        // 6. Rider picks up food
        postOrderStatus(orderId, "PICKED_UP", riderToken);

        // 7. Rider moves closer to customer (PICKED_UP stage GPS pings)
        postLocation(rider.getId(), riderToken, 12.9820, 77.5946);
        postLocation(rider.getId(), riderToken, 12.9900, 77.5946);

        // 8. Rider delivers food -> stream completes cleanly
        postOrderStatus(orderId, "DELIVERED", riderToken);

        // Wait for SSE emitter to complete after receiving DELIVERED over Redis Pub/Sub
        sseMvcResult.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(sseMvcResult))
                .andExpect(status().isOk());

        String rawSse = sseMvcResult.getResponse().getContentAsString();
        List<SseFrame> frames = parseSseFrames(rawSse);

        assertThat(frames).isNotEmpty();
        // First event is the immediate PLACED snapshot
        assertThat(frames.getFirst().eventName()).isEqualTo("snapshot");
        assertThat(frames.getFirst().data().get("status").asString()).isEqualTo("PLACED");

        // Verify all key lifecycle statuses arrived in order
        List<String> statuses = frames.stream()
                .map(f -> f.data().get("status").asString())
                .toList();
        assertThat(statuses).containsSubsequence("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED");

        // Verify rider_assigned event fired with the accepted rider's ID
        List<JsonNode> riderAssignedEvents = frames.stream()
                .filter(f -> "rider_assigned".equals(f.eventName()))
                .map(SseFrame::data)
                .toList();
        assertThat(riderAssignedEvents).isNotEmpty();
        assertThat(riderAssignedEvents.getFirst().get("rider_id").asString()).isEqualTo(rider.getId().toString());

        // Verify live location_update events arrived during READY with strictly decreasing ETAs
        List<JsonNode> readyLocationUpdates = frames.stream()
                .filter(f -> "location_update".equals(f.eventName()))
                .map(SseFrame::data)
                .filter(d -> "READY".equals(d.get("status").asString()))
                .toList();
        assertThat(readyLocationUpdates).hasSizeGreaterThanOrEqualTo(2);
        long firstReadyEta = readyLocationUpdates.getFirst().get("eta_seconds").asLong();
        long lastReadyEta = readyLocationUpdates.getLast().get("eta_seconds").asLong();
        assertThat(lastReadyEta).isLessThan(firstReadyEta);

        // Verify live location_update events arrived during PICKED_UP with strictly decreasing ETAs
        List<JsonNode> pickedUpLocationUpdates = frames.stream()
                .filter(f -> "location_update".equals(f.eventName()))
                .map(SseFrame::data)
                .filter(d -> "PICKED_UP".equals(d.get("status").asString()))
                .toList();
        assertThat(pickedUpLocationUpdates).hasSizeGreaterThanOrEqualTo(2);
        long firstPickedUpEta = pickedUpLocationUpdates.getFirst().get("eta_seconds").asLong();
        long lastPickedUpEta = pickedUpLocationUpdates.getLast().get("eta_seconds").asLong();
        assertThat(lastPickedUpEta).isLessThan(firstPickedUpEta);

        // Verify terminal DELIVERED event reports eta_seconds == 0
        JsonNode lastEvent = frames.getLast().data();
        assertThat(lastEvent.get("status").asString()).isEqualTo("DELIVERED");
        assertThat(lastEvent.get("eta_seconds").asLong()).isZero();
    }

    @Test
    void enforcesOwnershipAndNotFoundBeforeOpeningSseStream() throws Exception {
        // Unknown order -> 404 JSON error
        mockMvc.perform(get("/api/orders/{id}/track", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("ORDER_NOT_FOUND"));

        // Unauthenticated -> 401
        UUID orderId = createOrder("Idli", "100.00");
        mockMvc.perform(get("/api/orders/{id}/track", orderId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        // Malformed UUID -> 400
        mockMvc.perform(get("/api/orders/{id}/track", "not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_PARAMETER"));

        // Different customer -> 403 JSON error
        mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherCustomerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Different restaurant -> 403
        Actor otherRestaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Other Kitchen", "other-rest-track@tomato.test", "$2a$10$hash", 12.9760, 77.5946));
        String otherRestaurantToken = jwtService.issueToken(otherRestaurant.getId(), Role.RESTAURANT);
        mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherRestaurantToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Unassigned rider before assignment -> 403
        mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Advance order to READY and assign rider
        locationService.updateLocation(rider.getId(), 12.9700, 77.5946);
        sendSignedPaymentWebhook(orderId, "100.00");
        postOrderStatus(orderId, "ACCEPTED", restaurantToken);
        postOrderStatus(orderId, "READY", restaurantToken);
        DispatchOffer offer = awaitPendingOffer(orderId, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());

        // Different rider after assignment -> 403
        Actor otherRider = actorRepository.save(new Actor(
                Role.RIDER, "Other Rider", "other-rider-track@tomato.test", "$2a$10$hash", 12.9700, 77.5946));
        riderRepository.save(new Rider(otherRider.getId(), 2));
        String otherRiderToken = jwtService.issueToken(otherRider.getId(), Role.RIDER);
        mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherRiderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Owner restaurant, assigned rider, and ADMIN can all subscribe
        Actor admin = actorRepository.save(new Actor(
                Role.ADMIN, "Ops Admin", "admin-track@tomato.test", "$2a$10$hash", 12.9750, 77.5946));
        String adminToken = jwtService.issueToken(admin.getId(), Role.ADMIN);

        MvcResult restStream = mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult riderStream = mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult adminStream = mockMvc.perform(get("/api/orders/{id}/track", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(request().asyncStarted())
                .andReturn();

        // Cancel order to terminate all 3 SSE streams cleanly
        postOrderStatus(orderId, "CANCELLED", customerToken);
        for (MvcResult result : List.of(restStream, riderStream, adminStream)) {
            result.getAsyncResult(5000);
            mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());
            List<SseFrame> frames = parseSseFrames(result.getResponse().getContentAsString());
            assertThat(frames.getLast().data().get("status").asString()).isEqualTo("CANCELLED");
        }
    }

    @Test
    void replaysTerminalSnapshotsImmediatelyForDeliveredAndCancelledOrders() throws Exception {
        // 1. Delivered order replays terminal snapshot with eta_seconds == 0 and completes immediately
        locationService.updateLocation(rider.getId(), 12.9700, 77.5946);
        UUID deliveredOrderId = createOrder("Biryani", "250.00");
        sendSignedPaymentWebhook(deliveredOrderId, "250.00");
        postOrderStatus(deliveredOrderId, "ACCEPTED", restaurantToken);
        postOrderStatus(deliveredOrderId, "READY", restaurantToken);
        DispatchOffer offer = awaitPendingOffer(deliveredOrderId, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());
        postOrderStatus(deliveredOrderId, "PICKED_UP", riderToken);
        postOrderStatus(deliveredOrderId, "DELIVERED", riderToken);

        MvcResult deliveredResult = mockMvc.perform(get("/api/orders/{id}/track", deliveredOrderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        deliveredResult.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(deliveredResult)).andExpect(status().isOk());

        List<SseFrame> deliveredFrames = parseSseFrames(deliveredResult.getResponse().getContentAsString());
        assertThat(deliveredFrames).hasSize(1);
        assertThat(deliveredFrames.getFirst().eventName()).isEqualTo("snapshot");
        assertThat(deliveredFrames.getFirst().data().get("status").asString()).isEqualTo("DELIVERED");
        assertThat(deliveredFrames.getFirst().data().get("eta_seconds").asLong()).isZero();

        // 2. Live READY -> CANCELLED closes stream cleanly and subsequent subscribe replays CANCELLED immediately
        UUID cancelledOrderId = createOrder("Pulao", "180.00");
        MvcResult liveCancelStream = mockMvc.perform(get("/api/orders/{id}/track", cancelledOrderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        postOrderStatus(cancelledOrderId, "CANCELLED", customerToken);
        liveCancelStream.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(liveCancelStream)).andExpect(status().isOk());

        List<SseFrame> liveFrames = parseSseFrames(liveCancelStream.getResponse().getContentAsString());
        assertThat(liveFrames.getLast().data().get("status").asString()).isEqualTo("CANCELLED");
        JsonNode liveEta = liveFrames.getLast().data().path("eta_seconds");
        assertThat(liveEta.isMissingNode() || liveEta.isNull()).isTrue();

        MvcResult replayCancelResult = mockMvc.perform(get("/api/orders/{id}/track", cancelledOrderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        replayCancelResult.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(replayCancelResult)).andExpect(status().isOk());

        List<SseFrame> replayFrames = parseSseFrames(replayCancelResult.getResponse().getContentAsString());
        assertThat(replayFrames).hasSize(1);
        assertThat(replayFrames.getFirst().eventName()).isEqualTo("snapshot");
        assertThat(replayFrames.getFirst().data().get("status").asString()).isEqualTo("CANCELLED");
        JsonNode replayEta = replayFrames.getFirst().data().path("eta_seconds");
        assertThat(replayEta.isMissingNode() || replayEta.isNull()).isTrue();
    }

    @Test
    void recomputesSnapshotOnCacheMissAndIgnoresStaleStatusSnapshot() throws Exception {
        // 1. Delete cached snapshot while PICKED_UP -> subscriber gets recomputed snapshot with live rider coords
        locationService.updateLocation(rider.getId(), 12.9700, 77.5946);
        UUID pickedUpOrderId = createOrder("Dosa", "150.00");
        sendSignedPaymentWebhook(pickedUpOrderId, "150.00");
        postOrderStatus(pickedUpOrderId, "ACCEPTED", restaurantToken);
        postOrderStatus(pickedUpOrderId, "READY", restaurantToken);
        DispatchOffer offer = awaitPendingOffer(pickedUpOrderId, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());
        postOrderStatus(pickedUpOrderId, "PICKED_UP", riderToken);
        postLocation(rider.getId(), riderToken, 12.9850, 77.5946);

        redisTemplate.delete(TrackingPublisher.snapshotKey(pickedUpOrderId));

        MvcResult missStream = mockMvc.perform(get("/api/orders/{id}/track", pickedUpOrderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        postOrderStatus(pickedUpOrderId, "DELIVERED", riderToken);
        missStream.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(missStream)).andExpect(status().isOk());

        List<SseFrame> missFrames = parseSseFrames(missStream.getResponse().getContentAsString());
        JsonNode initialMiss = missFrames.getFirst().data();
        assertThat(missFrames.getFirst().eventName()).isEqualTo("snapshot");
        assertThat(initialMiss.get("status").asString()).isEqualTo("PICKED_UP");
        assertThat(initialMiss.get("rider_lat").asDouble()).isEqualTo(12.9850);
        assertThat(initialMiss.get("rider_lng").asDouble()).isEqualTo(77.5946);
        assertThat(initialMiss.get("eta_seconds").asLong()).isPositive();

        // 2. Write a stale PLACED snapshot while order is READY -> subscriber ignores stale status
        UUID staleOrderId = createOrder("Vada", "90.00");
        sendSignedPaymentWebhook(staleOrderId, "90.00");
        postOrderStatus(staleOrderId, "ACCEPTED", restaurantToken);
        postOrderStatus(staleOrderId, "READY", restaurantToken);

        TrackingEvent stalePlaced = new TrackingEvent(
                "status_update", staleOrderId, OrderStatus.PLACED, null, null, null, 9999L, Instant.now());
        redisTemplate.opsForValue().set(
                TrackingPublisher.snapshotKey(staleOrderId),
                jsonMapper.writeValueAsString(stalePlaced)
        );

        MvcResult staleStream = mockMvc.perform(get("/api/orders/{id}/track", staleOrderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        postOrderStatus(staleOrderId, "CANCELLED", customerToken);
        staleStream.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(staleStream)).andExpect(status().isOk());

        List<SseFrame> staleFrames = parseSseFrames(staleStream.getResponse().getContentAsString());
        assertThat(staleFrames.getFirst().eventName()).isEqualTo("snapshot");
        assertThat(staleFrames.getFirst().data().get("status").asString()).isEqualTo("READY");
    }

    @Test
    void fansOutLocationUpdatesAcrossCapacityTwoOrdersAndIgnoresIdleOrMalformedCacheEntries() throws Exception {
        // Idle rider location ping succeeds without errors or phantom snapshots
        postLocation(rider.getId(), riderToken, 12.9700, 77.5946);

        // Assign orderA (READY) and orderB (PICKED_UP) to the same capacity-2 rider
        UUID orderA = createOrder("Pongal", "120.00");
        sendSignedPaymentWebhook(orderA, "120.00");
        postOrderStatus(orderA, "ACCEPTED", restaurantToken);
        postOrderStatus(orderA, "READY", restaurantToken);
        DispatchOffer offerA = awaitPendingOffer(orderA, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offerA.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());

        UUID orderB = createOrder("Upma", "110.00");
        sendSignedPaymentWebhook(orderB, "110.00");
        postOrderStatus(orderB, "ACCEPTED", restaurantToken);
        postOrderStatus(orderB, "READY", restaurantToken);
        DispatchOffer offerB = awaitPendingOffer(orderB, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offerB.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());
        postOrderStatus(orderB, "PICKED_UP", riderToken);

        // Inject malformed and orphan entries into rider:active_orders to prove resilient fan-out
        redisTemplate.opsForSet().add(ActiveOrderCache.riderActiveOrdersKey(rider.getId()), "not-a-uuid");
        redisTemplate.opsForSet().add(ActiveOrderCache.riderActiveOrdersKey(rider.getId()), UUID.randomUUID().toString());

        MvcResult streamA = mockMvc.perform(get("/api/orders/{id}/track", orderA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult streamB = mockMvc.perform(get("/api/orders/{id}/track", orderB)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();

        // Single ping must fan out to BOTH orderA (READY) and orderB (PICKED_UP)
        postLocation(rider.getId(), riderToken, 12.9780, 77.5946);

        TrackingEvent snapA = trackingPublisher.getCachedSnapshot(orderA).orElseThrow();
        TrackingEvent snapB = trackingPublisher.getCachedSnapshot(orderB).orElseThrow();
        assertThat(snapA.status()).isEqualTo(OrderStatus.READY);
        assertThat(snapA.riderLat()).isEqualTo(12.9780);
        assertThat(snapB.status()).isEqualTo(OrderStatus.PICKED_UP);
        assertThat(snapB.riderLat()).isEqualTo(12.9780);

        postOrderStatus(orderA, "CANCELLED", customerToken);
        postOrderStatus(orderB, "DELIVERED", riderToken);

        streamA.getAsyncResult(5000);
        streamB.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(streamA)).andExpect(status().isOk());
        mockMvc.perform(asyncDispatch(streamB)).andExpect(status().isOk());

        List<SseFrame> framesA = parseSseFrames(streamA.getResponse().getContentAsString());
        List<SseFrame> framesB = parseSseFrames(streamB.getResponse().getContentAsString());
        assertThat(framesA.stream().anyMatch(f -> "location_update".equals(f.eventName()))).isTrue();
        assertThat(framesB.stream().anyMatch(f -> "location_update".equals(f.eventName()))).isTrue();
    }

    @Test
    void failedStatusTransitionDoesNotPublishPhantomTrackingSnapshot() throws Exception {
        UUID orderId = createOrder("Samosa", "60.00");

        // Invalid PLACED -> READY transition (skipping ACCEPTED) returns 409
        mockMvc.perform(post("/api/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "READY"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));

        assertThat(trackingPublisher.getCachedSnapshot(orderId)).isEmpty();
    }

    @Test
    void tombstoneBlocksLateNonTerminalPublishAndStaleUnassignedSnapshotIsIgnored() throws Exception {
        // 1. Stale unassigned READY snapshot (riderId == null) must be ignored once rider is assigned in Postgres
        locationService.updateLocation(rider.getId(), 12.9700, 77.5946);
        UUID assignedOrderId = createOrder("Uttapam", "140.00");
        sendSignedPaymentWebhook(assignedOrderId, "140.00");
        postOrderStatus(assignedOrderId, "ACCEPTED", restaurantToken);
        postOrderStatus(assignedOrderId, "READY", restaurantToken);
        DispatchOffer offer = awaitPendingOffer(assignedOrderId, Duration.ofSeconds(3));
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", rider.getId(), offer.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());

        TrackingEvent staleUnassignedReady = new TrackingEvent(
                "status_update", assignedOrderId, OrderStatus.READY, null, null, null, 9999L, Instant.now());
        redisTemplate.opsForValue().set(
                TrackingPublisher.snapshotKey(assignedOrderId),
                jsonMapper.writeValueAsString(staleUnassignedReady)
        );

        MvcResult assignedStream = mockMvc.perform(get("/api/orders/{id}/track", assignedOrderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(request().asyncStarted())
                .andReturn();

        // Capture pre-terminal order snapshot, advance to DELIVERED, then attempt late non-terminal publish
        var preTerminalOrder = orderRepository.findById(assignedOrderId).orElseThrow();
        postOrderStatus(assignedOrderId, "PICKED_UP", riderToken);
        postOrderStatus(assignedOrderId, "DELIVERED", riderToken);

        assignedStream.getAsyncResult(5000);
        mockMvc.perform(asyncDispatch(assignedStream)).andExpect(status().isOk());

        List<SseFrame> assignedFrames = parseSseFrames(assignedStream.getResponse().getContentAsString());
        assertThat(assignedFrames.getFirst().eventName()).isEqualTo("snapshot");
        assertThat(assignedFrames.getFirst().data().get("rider_id").asString()).isEqualTo(rider.getId().toString());
        assertThat(assignedFrames.getFirst().data().get("eta_seconds").asLong()).isNotEqualTo(9999L);

        // 2. Late rider_assigned / status_update(READY) after DELIVERED must be blocked by order:closed:<id>
        assertThat(redisTemplate.hasKey(ActiveOrderCache.orderClosedKey(assignedOrderId))).isTrue();
        trackingPublisher.publishRiderAssigned(preTerminalOrder, locationService.getRiderLocation(rider.getId()));
        trackingPublisher.publishStatusUpdate(preTerminalOrder, locationService.getRiderLocation(rider.getId()));

        TrackingEvent terminalSnapshot = trackingPublisher.getCachedSnapshot(assignedOrderId).orElseThrow();
        assertThat(terminalSnapshot.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(terminalSnapshot.etaSeconds()).isZero();
    }

    // --- Helpers ---

    private UUID createOrder(String itemName, String price) throws Exception {
        String createResponse = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "track-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurant_id": "%s",
                                  "items": [{"name": "%s", "quantity": 1, "unit_price": %s}],
                                  "dropoff_lat": 12.9950,
                                  "dropoff_lng": 77.5946
                                }
                                """.formatted(restaurant.getId(), itemName, price)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(jsonMapper.readTree(createResponse).get("id").asString());
    }

    private void sendSignedPaymentWebhook(UUID orderId, String amount) throws Exception {
        String rawBody = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(UUID.randomUUID(), orderId, amount).trim();
        long timestamp = Instant.now().getEpochSecond();
        String sig = signWebhook(timestamp, rawBody);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + timestamp + ",v1=" + sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk());
    }

    private String signWebhook(long timestamp, String rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    private void postOrderStatus(UUID orderId, String statusValue, String token) throws Exception {
        mockMvc.perform(post("/api/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "%s"}
                                """.formatted(statusValue)))
                .andExpect(status().isOk());
    }

    private void postLocation(UUID riderId, String token, double lat, double lng) throws Exception {
        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": %s, "lng": %s}
                                """.formatted(lat, lng)))
                .andExpect(status().isOk());
    }

    private DispatchOffer awaitPendingOffer(UUID orderId, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            for (DispatchOffer offer : dispatchOfferRepository.findAll()) {
                if (offer.getOrderId().equals(orderId) && offer.getStatus() == OfferStatus.PENDING) {
                    return offer;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for PENDING offer on order " + orderId);
    }

    private List<SseFrame> parseSseFrames(String rawSse) {
        List<SseFrame> frames = new ArrayList<>();
        String currentEvent = "message";
        for (String rawLine : rawSse.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith(":")) {
                continue;
            }
            if (line.startsWith("event:")) {
                currentEvent = line.substring("event:".length()).trim();
            } else if (line.startsWith("data:")) {
                String json = line.substring("data:".length()).trim();
                frames.add(new SseFrame(currentEvent, jsonMapper.readTree(json)));
                currentEvent = "message";
            }
        }
        return frames;
    }

    private record SseFrame(String eventName, JsonNode data) {}
}