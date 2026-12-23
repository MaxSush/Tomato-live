package com.tomato.live.orders;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrderStatusIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private RiderRepository riderRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Autowired
    private JwtService jwtService;

    private Actor customer;
    private Actor restaurant;
    private Actor riderActor;

    private String customerToken;
    private String restaurantToken;
    private String otherRestaurantToken;
    private String riderToken;
    private String otherRiderToken;
    private String adminToken;

    @BeforeEach
    void setUp() {
        cleanDb();
        customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha@status.test", "$2a$10$hash", 12.9716, 77.5946
        ));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Garden", "spice@status.test", "$2a$10$hash", 12.9700, 77.5900
        ));
        Actor otherRestaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Other Kitchen", "other@status.test", "$2a$10$hash", 12.9720, 77.5910
        ));
        riderActor = actorRepository.save(new Actor(
                Role.RIDER, "Ravi", "ravi@status.test", "$2a$10$hash", 12.9705, 77.5905
        ));
        riderRepository.save(new Rider(riderActor.getId(), 2));

        Actor otherRiderActor = actorRepository.save(new Actor(
                Role.RIDER, "Kiran", "kiran@status.test", "$2a$10$hash", 12.9710, 77.5910
        ));
        riderRepository.save(new Rider(otherRiderActor.getId(), 2));

        customerToken = jwtService.issueToken(customer.getId(), Role.CUSTOMER);
        restaurantToken = jwtService.issueToken(restaurant.getId(), Role.RESTAURANT);
        otherRestaurantToken = jwtService.issueToken(otherRestaurant.getId(), Role.RESTAURANT);
        riderToken = jwtService.issueToken(riderActor.getId(), Role.RIDER);
        otherRiderToken = jwtService.issueToken(otherRiderActor.getId(), Role.RIDER);
        adminToken = jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);
    }

    @AfterEach
    void cleanDb() {
        idempotencyKeyRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        actorRepository.deleteAll();
    }

    @Test
    void unpaidOrderCannotBeAcceptedUntilPaymentSucceeds() throws Exception {
        Order order = createPlacedOrder();

        // Blocked while payment_status is PENDING
        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("PAYMENT_NOT_SUCCEEDED"));

        // Mark paid (simulating webhook) -> ACCEPTED now succeeds
        order.markPaymentSucceeded();
        orderRepository.save(order);

        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"));
    }

    @Test
    void fullHappyPathDecrementsRiderActiveOrdersAndBlocksPostDeliveredUpdates() throws Exception {
        Order order = createPlacedOrder();
        order.markPaymentSucceeded();
        orderRepository.save(order);

        // PLACED -> ACCEPTED -> READY (by restaurant)
        updateStatus(order.getId(), restaurantToken, "ACCEPTED").andExpect(status().isOk());
        updateStatus(order.getId(), restaurantToken, "READY").andExpect(status().isOk());

        // READY -> PICKED_UP fails with 409 if no rider is assigned yet
        updateStatus(order.getId(), riderToken, "PICKED_UP")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("NO_RIDER_ASSIGNED"));

        // Assign rider with active_orders = 1
        Order readyOrder = orderRepository.findById(order.getId()).orElseThrow();
        readyOrder.assignRider(riderActor.getId());
        orderRepository.save(readyOrder);
        Rider rider = riderRepository.findById(riderActor.getId()).orElseThrow();
        rider.setActiveOrders(1);
        riderRepository.save(rider);

        // Wrong rider gets 403
        updateStatus(order.getId(), otherRiderToken, "PICKED_UP")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Assigned rider picks up
        updateStatus(order.getId(), riderToken, "PICKED_UP")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        // Cannot cancel after PICKED_UP
        updateStatus(order.getId(), customerToken, "CANCELLED")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));

        // Assigned rider delivers -> active_orders drops back to 0
        updateStatus(order.getId(), riderToken, "DELIVERED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        Rider updatedRider = riderRepository.findById(riderActor.getId()).orElseThrow();
        assertThat(updatedRider.getActiveOrders()).isZero();

        // Terminal state cannot transition again
        updateStatus(order.getId(), adminToken, "CANCELLED")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));
    }

    @Test
    void cancellingAssignedReadyOrderFreesRiderCapacity() throws Exception {
        Order order = createPlacedOrder();
        order.markPaymentSucceeded();
        orderRepository.save(order);

        updateStatus(order.getId(), restaurantToken, "ACCEPTED").andExpect(status().isOk());
        updateStatus(order.getId(), restaurantToken, "READY").andExpect(status().isOk());

        Order readyOrder = orderRepository.findById(order.getId()).orElseThrow();
        readyOrder.assignRider(riderActor.getId());
        orderRepository.save(readyOrder);
        Rider rider = riderRepository.findById(riderActor.getId()).orElseThrow();
        rider.setActiveOrders(1);
        riderRepository.save(rider);

        updateStatus(order.getId(), customerToken, "CANCELLED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        Rider freedRider = riderRepository.findById(riderActor.getId()).orElseThrow();
        assertThat(freedRider.getActiveOrders()).isZero();
    }

    @Test
    void illegalJumpsAndUnauthorizedRolesAreRejected() throws Exception {
        Order order = createPlacedOrder();
        order.markPaymentSucceeded();
        orderRepository.save(order);

        // Illegal jump: PLACED -> READY (409)
        updateStatus(order.getId(), restaurantToken, "READY")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));

        // Wrong role: customer cannot ACCEPT (403)
        updateStatus(order.getId(), customerToken, "ACCEPTED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Wrong restaurant cannot ACCEPT (403)
        updateStatus(order.getId(), otherRestaurantToken, "ACCEPTED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Rider cannot CANCEL (403)
        updateStatus(order.getId(), riderToken, "CANCELLED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));
    }

    @ParameterizedTest
    @CsvSource({
            "PLACED, READY",
            "PLACED, PICKED_UP",
            "PLACED, DELIVERED",
            "PLACED, PLACED",
            "ACCEPTED, PLACED",
            "ACCEPTED, ACCEPTED",
            "ACCEPTED, PICKED_UP",
            "ACCEPTED, DELIVERED",
            "READY, PLACED",
            "READY, ACCEPTED",
            "READY, READY",
            "READY, DELIVERED",
            "PICKED_UP, PLACED",
            "PICKED_UP, ACCEPTED",
            "PICKED_UP, READY",
            "PICKED_UP, PICKED_UP",
            "PICKED_UP, CANCELLED",
            "DELIVERED, PLACED",
            "DELIVERED, ACCEPTED",
            "DELIVERED, READY",
            "DELIVERED, PICKED_UP",
            "DELIVERED, DELIVERED",
            "DELIVERED, CANCELLED",
            "CANCELLED, PLACED",
            "CANCELLED, ACCEPTED",
            "CANCELLED, READY",
            "CANCELLED, PICKED_UP",
            "CANCELLED, DELIVERED",
            "CANCELLED, CANCELLED"
    })
    void illegalStateTransitionsMatrixReturns409Conflict(OrderStatus fromStatus, OrderStatus targetStatus) throws Exception {
        Order order = createOrderInStatus(fromStatus);

        updateStatus(order.getId(), adminToken, targetStatus.name())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("INVALID_STATUS_TRANSITION"));
    }

    @Test
    void phaseTimestampsArePersistedAcrossLifecycle() throws Exception {
        Order order = createPlacedOrder();
        order.markPaymentSucceeded();
        orderRepository.save(order);

        updateStatus(order.getId(), restaurantToken, "ACCEPTED").andExpect(status().isOk());
        Order accepted = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(accepted.getAcceptedAt()).isNotNull();
        assertThat(accepted.getReadyAt()).isNull();

        updateStatus(order.getId(), restaurantToken, "READY").andExpect(status().isOk());
        Order ready = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(ready.getReadyAt()).isNotNull();

        ready.assignRider(riderActor.getId());
        orderRepository.save(ready);
        Rider rider = riderRepository.findById(riderActor.getId()).orElseThrow();
        rider.setActiveOrders(1);
        riderRepository.save(rider);

        updateStatus(order.getId(), riderToken, "PICKED_UP").andExpect(status().isOk());
        Order pickedUp = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(pickedUp.getPickedUpAt()).isNotNull();

        updateStatus(order.getId(), riderToken, "DELIVERED").andExpect(status().isOk());
        Order delivered = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(delivered.getDeliveredAt()).isNotNull();
        assertThat(delivered.getCancelledAt()).isNull();
    }

    @Test
    void cancellingPlacedAndAcceptedOrdersSucceedsAndSupportsAdmin() throws Exception {
        Order placedUnpaid = createPlacedOrder();
        String otherCustomerToken = jwtService.issueToken(UUID.randomUUID(), Role.CUSTOMER);

        updateStatus(placedUnpaid.getId(), otherCustomerToken, "CANCELLED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        updateStatus(placedUnpaid.getId(), otherRestaurantToken, "CANCELLED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        updateStatus(placedUnpaid.getId(), customerToken, "CANCELLED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(orderRepository.findById(placedUnpaid.getId()).orElseThrow().getCancelledAt()).isNotNull();

        Order acceptedOrder = createOrderInStatus(OrderStatus.ACCEPTED);
        updateStatus(acceptedOrder.getId(), restaurantToken, "CANCELLED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(orderRepository.findById(acceptedOrder.getId()).orElseThrow().getCancelledAt()).isNotNull();

        Order paidPlaced = createPlacedOrder();
        paidPlaced.markPaymentSucceeded();
        orderRepository.save(paidPlaced);
        updateStatus(paidPlaced.getId(), adminToken, "ACCEPTED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    @Test
    void wrongRiderOnAnyTargetStateAndInvalidRequestsReturnExpectedErrors() throws Exception {
        mockMvc.perform(post("/api/orders/{id}/status", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        updateStatus(UUID.randomUUID(), adminToken, "ACCEPTED")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("ORDER_NOT_FOUND"));

        Order readyAssigned = createOrderInStatus(OrderStatus.READY);
        mockMvc.perform(post("/api/orders/{id}/status", readyAssigned.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/orders/{id}/status", readyAssigned.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "UNKNOWN"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MALFORMED_REQUEST_BODY"));

        // Wrong rider gets 403 even for DELIVERED while order is still in READY
        updateStatus(readyAssigned.getId(), otherRiderToken, "DELIVERED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));
    }

    @Test
    void concurrentDeliverRequestsDecrementRiderActiveOrdersExactlyOnce() throws Exception {
        Order pickedUp = createOrderInStatus(OrderStatus.PICKED_UP);
        Rider rider = riderRepository.findById(riderActor.getId()).orElseThrow();
        rider.setActiveOrders(2);
        riderRepository.save(rider);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<Integer> first = pool.submit(() -> {
                ready.countDown();
                start.await();
                return updateStatus(pickedUp.getId(), riderToken, "DELIVERED")
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> second = pool.submit(() -> {
                ready.countDown();
                start.await();
                return updateStatus(pickedUp.getId(), riderToken, "DELIVERED")
                        .andReturn().getResponse().getStatus();
            });

            ready.await();
            start.countDown();

            List<Integer> statuses = List.of(first.get(), second.get());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            assertThat(riderRepository.findById(riderActor.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private Order createOrderInStatus(OrderStatus status) {
        Order order = createPlacedOrder();
        order.markPaymentSucceeded();
        Instant now = Instant.now();
        switch (status) {
            case PLACED -> {
            }
            case ACCEPTED -> order.transitionTo(OrderStatus.ACCEPTED, now);
            case READY -> {
                order.transitionTo(OrderStatus.ACCEPTED, now);
                order.transitionTo(OrderStatus.READY, now);
                order.assignRider(riderActor.getId());
            }
            case PICKED_UP -> {
                order.transitionTo(OrderStatus.ACCEPTED, now);
                order.transitionTo(OrderStatus.READY, now);
                order.assignRider(riderActor.getId());
                order.transitionTo(OrderStatus.PICKED_UP, now);
            }
            case DELIVERED -> {
                order.transitionTo(OrderStatus.ACCEPTED, now);
                order.transitionTo(OrderStatus.READY, now);
                order.assignRider(riderActor.getId());
                order.transitionTo(OrderStatus.PICKED_UP, now);
                order.transitionTo(OrderStatus.DELIVERED, now);
            }
            case CANCELLED -> order.transitionTo(OrderStatus.CANCELLED, now);
        }
        return orderRepository.save(order);
    }

    private Order createPlacedOrder() {
        return orderRepository.save(new Order(
                customer.getId(),
                restaurant.getId(),
                new BigDecimal("250.00"),
                "[{\"name\":\"Biryani\",\"quantity\":1,\"unit_price\":250.00}]",
                12.9700,
                77.5900,
                12.9716,
                77.5946
        ));
    }

    private org.springframework.test.web.servlet.ResultActions updateStatus(
            UUID orderId, String token, String statusValue) throws Exception {
        return mockMvc.perform(post("/api/orders/{id}/status", orderId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"status": "%s"}
                        """.formatted(statusValue)));
    }
}