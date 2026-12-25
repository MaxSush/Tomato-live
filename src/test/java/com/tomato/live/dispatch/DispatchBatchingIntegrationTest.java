package com.tomato.live.dispatch;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.dispatch.entity.DispatchOffer;
import com.tomato.live.dispatch.repository.DispatchOfferRepository;
import com.tomato.live.dispatch.service.ActiveOrderCache;
import com.tomato.live.dispatch.service.DispatchOfferService;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.support.AbstractIntegrationTest;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
        "app.dispatch.batching-enabled=true",
        "app.dispatch.poll-interval-ms=600000",
        "app.dispatch.timeout-scan-interval-ms=600000",
        "app.dispatch.sweeper-interval-ms=600000"
})
class DispatchBatchingIntegrationTest extends AbstractIntegrationTest {

    // Restaurant at (12.9716, 77.5946)
    private static final double REST_LAT = 12.9716;
    private static final double REST_LNG = 77.5946;

    @Autowired private MockMvc mockMvc;
    @Autowired private ActorRepository actorRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private IdempotencyKeyRepository idempotencyKeyRepository;
    @Autowired private DispatchOfferRepository dispatchOfferRepository;
    @Autowired private DispatchService dispatchService;
    @Autowired private DispatchOfferService dispatchOfferService;
    @Autowired private LocationService locationService;
    @Autowired private ActiveOrderCache activeOrderCache;
    @Autowired private TrackingPublisher trackingPublisher;
    @Autowired private EtaService etaService;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private JwtService jwtService;

    private Actor customer1;
    private Actor customer2;
    private Actor restaurant;

    @BeforeEach
    void setUp() {
        cleanState();
        customer1 = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha-batch@tomato.test", "$2a$10$hash", 12.9896, REST_LNG));
        customer2 = actorRepository.save(new Actor(
                Role.CUSTOMER, "Vikram", "vikram-batch@tomato.test", "$2a$10$hash", 13.0076, REST_LNG));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Hub", "spice-batch@tomato.test", "$2a$10$hash", REST_LAT, REST_LNG));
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
    void qualifyingOnRouteSecondOrderBatchesToBusyRiderAndUpdatesSequentialEtas() throws Exception {
        // Busy rider (active_orders=1, capacity=2) right at Spice Hub
        Actor busyRider = createRider("busy-batch@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), REST_LAT, REST_LNG);

        // Idle rider ~2.2 km south of Spice Hub
        Actor farIdleRider = createRider("idle-far@tomato.test", 2, 0);
        locationService.updateLocation(farIdleRider.getId(), 12.9516, REST_LNG);

        // Order 1 already assigned to busyRider, going ~2 km north
        Order order1 = createOrder(customer1.getId(), OrderStatus.READY, busyRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(busyRider.getId(), order1);

        // Order 2 is READY at Spice Hub going ~4 km north (exact collinear route)
        Order order2 = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 13.0076, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(busyRider.getId());

        // Accept Order 2 -> rider now has 2 active orders
        dispatchOfferService.acceptOffer(busyRider.getId(), offer.getId());
        assertThat(riderRepository.findById(busyRider.getId()).orElseThrow().getActiveOrders()).isEqualTo(2);

        // Order 2 immediately gets sequential Stop 2 ETA (strictly greater than Order 1 AND direct solo READY ETA)
        TrackingEvent snap1AfterAccept = trackingPublisher.getCachedSnapshot(order1.getId()).orElseThrow();
        TrackingEvent snap2AfterAccept = trackingPublisher.getCachedSnapshot(order2.getId()).orElseThrow();
        long directOrder2ReadyEta = etaService.computeEtaSeconds(
                OrderStatus.READY, REST_LAT, REST_LNG, 13.0076, REST_LNG, REST_LAT, REST_LNG);
        assertThat(snap2AfterAccept.etaSeconds()).isGreaterThan(snap1AfterAccept.etaSeconds());
        assertThat(snap2AfterAccept.etaSeconds()).isGreaterThan(directOrder2ReadyEta);

        // Both orders marked PICKED_UP -> GPS ping publishes sequential Stop 1 -> Stop 2 ETAs
        String busyRiderToken = jwtService.issueToken(busyRider.getId(), Role.RIDER);
        postStatus(order1.getId(), "PICKED_UP", busyRiderToken);
        postStatus(order2.getId(), "PICKED_UP", busyRiderToken);

        // Rider moves halfway toward Stop 1 (12.9806, REST_LNG)
        locationService.updateLocation(busyRider.getId(), 12.9806, REST_LNG);
        TrackingEvent batchedStop1 = trackingPublisher.getCachedSnapshot(order1.getId()).orElseThrow();
        TrackingEvent batchedStop2 = trackingPublisher.getCachedSnapshot(order2.getId()).orElseThrow();
        long directOrder2Eta = etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, REST_LAT, REST_LNG, 13.0076, REST_LNG, 12.9806, REST_LNG);

        // Stop 2 ETA includes the +60s handover at Stop 1 on top of direct distance
        assertThat(batchedStop2.etaSeconds()).isGreaterThan(batchedStop1.etaSeconds());
        assertThat(batchedStop2.etaSeconds()).isGreaterThan(directOrder2Eta);

        // Deliver Stop 1 -> Stop 2 immediately refreshes to its shorter direct solo ETA
        postStatus(order1.getId(), "DELIVERED", busyRiderToken);
        TrackingEvent soloOrder2AfterDeliver = trackingPublisher.getCachedSnapshot(order2.getId()).orElseThrow();
        assertThat(soloOrder2AfterDeliver.etaSeconds()).isEqualTo(directOrder2Eta);
        assertThat(riderRepository.findById(busyRider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
    }

    @Test
    void highDetourOppositeDirectionOrderPrefersIdleRiderOverBusyRider() {
        // Busy rider at Spice Hub heading 2 km north
        Actor busyRider = createRider("busy-detour@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), REST_LAT, REST_LNG);
        Order order1 = createOrder(customer1.getId(), OrderStatus.READY, busyRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(busyRider.getId(), order1);

        // Idle rider ~2.2 km away
        Actor idleRider = createRider("idle-detour@tomato.test", 2, 0);
        locationService.updateLocation(idleRider.getId(), 12.9516, REST_LNG);

        // Order 2 is READY at Spice Hub going ~2.5 km SOUTH (opposite direction -> huge detour)
        Order oppositeOrder = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 12.9490, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(oppositeOrder.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(idleRider.getId());
    }

    @Test
    void farBusyRiderLosesToCloserIdleRiderEvenForSameRestaurant() {
        // Busy rider ~2.8 km south of Spice Hub (P1 == P2, zero detour, but far from P1!)
        Actor farBusyRider = createRider("far-busy@tomato.test", 2, 1);
        locationService.updateLocation(farBusyRider.getId(), 12.9464, REST_LNG);
        Order order1 = createOrder(customer1.getId(), OrderStatus.READY, farBusyRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(farBusyRider.getId(), order1);

        // Idle rider ~2.0 km south of Spice Hub (closer than farBusyRider)
        Actor closerIdleRider = createRider("closer-idle@tomato.test", 2, 0);
        locationService.updateLocation(closerIdleRider.getId(), 12.9536, REST_LNG);

        Order order2 = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 13.0076, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(closerIdleRider.getId());
    }

    @Test
    void riderAtCapacityTwoNeverReceivesThirdOrder() {
        // Full rider standing right at Spice Hub (active_orders == capacity == 2)
        Actor fullRider = createRider("full-cap2@tomato.test", 2, 2);
        locationService.updateLocation(fullRider.getId(), REST_LAT, REST_LNG);
        createOrder(customer1.getId(), OrderStatus.READY, fullRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        createOrder(customer2.getId(), OrderStatus.READY, fullRider.getId(), REST_LAT, REST_LNG, 13.0076, REST_LNG);

        // Farther idle rider (~2.2 km away)
        Actor idleRider = createRider("idle-cap2@tomato.test", 2, 0);
        locationService.updateLocation(idleRider.getId(), 12.9516, REST_LNG);

        Order thirdOrder = createOrder(customer1.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 12.9950, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(thirdOrder.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(idleRider.getId());
    }

    @Test
    void triangleInequalityExpandsToNextRadiusWhenBusyRiderScoreExceedsCurrentRadius() {
        // Busy rider ~2.9 km south (inside 3.0 km radius), score = ~2.9 + 0.3 = ~3.2 km (> 3.0 km!)
        Actor busyRider = createRider("tri-busy@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), 12.9455, REST_LNG);
        Order order1 = createOrder(customer1.getId(), OrderStatus.READY, busyRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(busyRider.getId(), order1);

        // Idle rider ~3.07 km south (outside 3.0 km radius, inside 6.0 km radius, beats ~3.2 km!)
        Actor outerIdleRider = createRider("tri-idle@tomato.test", 2, 0);
        locationService.updateLocation(outerIdleRider.getId(), 12.9440, REST_LNG);

        Order order2 = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 13.0076, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(outerIdleRider.getId());
    }

    @Test
    void pickupProximityGateBlocksBatchWhenPickedUpRiderIsTooFarFromNewRestaurant() {
        // Busy rider carrying PICKED_UP order is ~1.2 km north of Spice Hub (> 0.8 km pickup proximity gate)
        Actor busyRider = createRider("prox-busy@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), 12.9824, REST_LNG);
        Order order1 = createOrder(customer1.getId(), OrderStatus.PICKED_UP, busyRider.getId(), REST_LAT, REST_LNG, 12.9986, REST_LNG);
        activeOrderCache.addActiveOrder(busyRider.getId(), order1);

        // Idle rider ~2.2 km south
        Actor idleRider = createRider("prox-idle@tomato.test", 2, 0);
        locationService.updateLocation(idleRider.getId(), 12.9516, REST_LNG);

        Order order2 = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 13.0076, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(idleRider.getId());
    }

    @Test
    void fallbackAssignsLeastDetourBusyRiderWhenZeroIdleAndZeroQualifyingRidersExist() {
        // Moderate detour rider heading 2 km north (detour total vs 3 km south = ~4 km)
        Actor moderateRider = createRider("fb-mod@tomato.test", 2, 1);
        locationService.updateLocation(moderateRider.getId(), REST_LAT, REST_LNG);
        Order modOrder = createOrder(customer1.getId(), OrderStatus.READY, moderateRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(moderateRider.getId(), modOrder);

        // Extreme detour rider heading 5 km north (detour total vs 3 km south = ~6 km)
        Actor extremeRider = createRider("fb-ext@tomato.test", 2, 1);
        locationService.updateLocation(extremeRider.getId(), REST_LAT, REST_LNG);
        Order extOrder = createOrder(customer1.getId(), OrderStatus.READY, extremeRider.getId(), REST_LAT, REST_LNG, 13.0166, REST_LNG);
        activeOrderCache.addActiveOrder(extremeRider.getId(), extOrder);

        // Candidate order heading 3 km south -> both fail 1.5 km detour gate, moderateRider wins fallback
        Order southOrder = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 12.9446, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(southOrder.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(moderateRider.getId());
    }

    @Test
    void mixedPickedUpOrderOneBatchesWithNearbyReadyOrderTwo() {
        // Rider carrying PICKED_UP order1 is 0.2 km north of Spice Hub (<= 0.8 km gate), collinear north route
        Actor busyRider = createRider("mixed-busy@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), 12.9734, REST_LNG);
        Order order1 = createOrder(customer1.getId(), OrderStatus.PICKED_UP, busyRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(busyRider.getId(), order1);

        // Idle rider ~2.2 km south
        Actor idleRider = createRider("mixed-idle@tomato.test", 2, 0);
        locationService.updateLocation(idleRider.getId(), 12.9516, REST_LNG);

        Order order2 = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 13.0076, REST_LNG);

        DispatchOffer offer = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(busyRider.getId());
    }

    @Test
    void cancellingStopOneImmediatelyRefreshesStopTwoBackToDirectEta() throws Exception {
        Actor busyRider = createRider("cancel-stop1@tomato.test", 2, 1);
        locationService.updateLocation(busyRider.getId(), REST_LAT, REST_LNG);

        Order order1 = createOrder(customer1.getId(), OrderStatus.READY, busyRider.getId(), REST_LAT, REST_LNG, 12.9896, REST_LNG);
        activeOrderCache.addActiveOrder(busyRider.getId(), order1);

        Order order2 = createOrder(customer2.getId(), OrderStatus.READY, null, REST_LAT, REST_LNG, 13.0076, REST_LNG);
        DispatchOffer offer = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        dispatchOfferService.acceptOffer(busyRider.getId(), offer.getId());

        long directOrder2ReadyEta = etaService.computeEtaSeconds(
                OrderStatus.READY, REST_LAT, REST_LNG, 13.0076, REST_LNG, REST_LAT, REST_LNG);
        TrackingEvent batchedOrder2 = trackingPublisher.getCachedSnapshot(order2.getId()).orElseThrow();
        assertThat(batchedOrder2.etaSeconds()).isGreaterThan(directOrder2ReadyEta);

        // Customer 1 cancels Stop 1 -> Stop 2 immediately drops to solo direct READY ETA
        String customer1Token = jwtService.issueToken(customer1.getId(), Role.CUSTOMER);
        postStatus(order1.getId(), "CANCELLED", customer1Token);

        TrackingEvent soloOrder2AfterCancel = trackingPublisher.getCachedSnapshot(order2.getId()).orElseThrow();
        assertThat(soloOrder2AfterCancel.etaSeconds()).isEqualTo(directOrder2ReadyEta);
        assertThat(riderRepository.findById(busyRider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
    }

    // --- Helpers ---

    private Actor createRider(String email, int capacity, int activeOrders) {
        Actor actor = actorRepository.save(new Actor(
                Role.RIDER, "Rider-" + email, email, "$2a$10$hash", REST_LAT, REST_LNG));
        Rider rider = new Rider(actor.getId(), capacity);
        rider.setActiveOrders(activeOrders);
        riderRepository.save(rider);
        return actor;
    }

    private Order createOrder(
            UUID customerId,
            OrderStatus status,
            UUID riderId,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng) {
        Order order = new Order(
                customerId,
                restaurant.getId(),
                new BigDecimal("250.00"),
                "[{\"name\":\"Biryani\",\"quantity\":1,\"unit_price\":250.00}]",
                pickupLat,
                pickupLng,
                dropoffLat,
                dropoffLng
        );
        order.markPaymentSucceeded();
        Instant now = Instant.now();
        if (status == OrderStatus.ACCEPTED || status == OrderStatus.READY
                || status == OrderStatus.PICKED_UP || status == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.ACCEPTED, now);
        }
        if (status == OrderStatus.READY || status == OrderStatus.PICKED_UP
                || status == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.READY, now);
        }
        if (status == OrderStatus.PICKED_UP || status == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.PICKED_UP, now);
        }
        if (status == OrderStatus.DELIVERED) {
            order.transitionTo(OrderStatus.DELIVERED, now);
        }
        if (status == OrderStatus.CANCELLED) {
            order.transitionTo(OrderStatus.CANCELLED, now);
        }
        order.setRiderId(riderId);
        return orderRepository.saveAndFlush(order);
    }

    private void postStatus(UUID orderId, String statusValue, String token) throws Exception {
        mockMvc.perform(post("/api/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "%s"}
                                """.formatted(statusValue)))
                .andExpect(status().isOk());
    }
}