package com.tomato.live.orders;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrdersIntegrationTest extends AbstractIntegrationTest {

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

    @Autowired
    private JsonMapper jsonMapper;

    private Actor otherCustomer;
    private Actor restaurant;
    private String customerToken;
    private String otherCustomerToken;
    private String restaurantToken;
    private String adminToken;

    @BeforeEach
    void setUp() {
        cleanDb();
        Actor customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha@orders.test", "$2a$10$hash", 12.9716, 77.5946
        ));
        otherCustomer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Vikram", "vikram@orders.test", "$2a$10$hash", 12.9750, 77.5990
        ));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Garden", "spice@orders.test", "$2a$10$hash", 12.9700, 77.5900
        ));
        customerToken = jwtService.issueToken(customer.getId(), Role.CUSTOMER);
        otherCustomerToken = jwtService.issueToken(otherCustomer.getId(), Role.CUSTOMER);
        restaurantToken = jwtService.issueToken(restaurant.getId(), Role.RESTAURANT);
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
    void createOrderRequiresIdempotencyKeyHeader() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 2)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MISSING_HEADER"))
                .andExpect(jsonPath("$.path").value("/api/orders"));
    }

    @Test
    void createOrderComputesTotalAndReplaysIdenticalResponseForSameKey() throws Exception {
        String key = "order-key-1";
        String body = orderPayload(restaurant.getId(), 2);

        String firstJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.payment_status").value("PENDING"))
                .andExpect(jsonPath("$.total").value(250.00))
                .andReturn().getResponse().getContentAsString();

        String secondJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        assertThat(secondJson).isEqualTo(firstJson);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void reusingIdempotencyKeyWithDifferentPayloadReturns409Conflict() throws Exception {
        String key = "order-key-conflict";

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 3)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void tenConcurrentIdenticalRequestsCreateExactlyOneOrder() throws Exception {
        int threads = 10;
        String key = "concurrent-key-1";
        String body = orderPayload(restaurant.getId(), 2);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try {
            List<Future<OrderResponse>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    String json = mockMvc.perform(post("/api/orders")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                                    .header("Idempotency-Key", key)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                            .andExpect(status().isCreated())
                            .andReturn().getResponse().getContentAsString();
                    return jsonMapper.readValue(json, OrderResponse.class);
                }));
            }

            ready.await();
            start.countDown();

            Set<UUID> orderIds = new HashSet<>();
            for (Future<OrderResponse> future : futures) {
                orderIds.add(future.get().id());
            }

            assertThat(orderIds).hasSize(1);
            assertThat(orderRepository.count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void getOrderEnforcesOwnershipAndValidatesUuid() throws Exception {
        String createdJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "get-access-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId = jsonMapper.readValue(createdJson, OrderResponse.class).id();

        // Owner customer, restaurant, and admin can read
        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.total").value(125.00));

        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        // Different customer is forbidden (403)
        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherCustomerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Non-customer cannot place orders (403)
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .header("Idempotency-Key", "rest-cant-order")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Malformed UUID returns 400
        mockMvc.perform(get("/api/orders/not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_PARAMETER"));
    }

    @Test
    void createOrderScopesIdempotencyKeyPerCustomer() throws Exception {
        String sharedKey = "shared-customer-key";

        String firstJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        String secondJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherCustomerToken)
                        .header("Idempotency-Key", sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        UUID firstId = jsonMapper.readValue(firstJson, OrderResponse.class).id();
        UUID secondId = jsonMapper.readValue(secondJson, OrderResponse.class).id();

        assertThat(secondId).isNotEqualTo(firstId);
        assertThat(orderRepository.count()).isEqualTo(2);
    }

    @Test
    void createOrderRejectsBlankOrOversizedIdempotencyKey() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_IDEMPOTENCY_KEY"));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "x".repeat(256))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_IDEMPOTENCY_KEY"));
    }

    @Test
    void createOrderFallsBackToCustomerLocationAndRejectsPartialOrMissingDropoff() throws Exception {
        String payloadWithoutDropoff = """
                {
                  "restaurant_id": "%s",
                  "items": [
                    {"name": "Paneer Tikka", "quantity": 1, "unit_price": 125.00}
                  ]
                }
                """.formatted(restaurant.getId());

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "fallback-dropoff-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payloadWithoutDropoff))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.pickup_lat").value(12.9700))
                .andExpect(jsonPath("$.pickup_lng").value(77.5900))
                .andExpect(jsonPath("$.dropoff_lat").value(12.9716))
                .andExpect(jsonPath("$.dropoff_lng").value(77.5946));

        String partialDropoffPayload = """
                {
                  "restaurant_id": "%s",
                  "items": [
                    {"name": "Paneer Tikka", "quantity": 1, "unit_price": 125.00}
                  ],
                  "dropoff_lat": 12.9750
                }
                """.formatted(restaurant.getId());

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "partial-dropoff-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(partialDropoffPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_DROPOFF_LOCATION"));

        Actor customerWithoutCoords = actorRepository.save(new Actor(
                Role.CUSTOMER, "No Loc", "noloc@orders.test", "$2a$10$hash", null, null
        ));
        String noLocToken = jwtService.issueToken(customerWithoutCoords.getId(), Role.CUSTOMER);

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + noLocToken)
                        .header("Idempotency-Key", "missing-dropoff-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payloadWithoutDropoff))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MISSING_DROPOFF_LOCATION"));
    }

    @Test
    void createOrderValidatesRestaurantExistsRoleAndLocation() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "missing-rest-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(UUID.randomUUID(), 1)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("RESTAURANT_NOT_FOUND"));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "wrong-role-rest-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(otherCustomer.getId(), 1)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("RESTAURANT_NOT_FOUND"));

        Actor restaurantWithoutCoords = actorRepository.save(new Actor(
                Role.RESTAURANT, "No Loc Kitchen", "rest-noloc@orders.test", "$2a$10$hash", null, null
        ));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "rest-no-coords-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurantWithoutCoords.getId(), 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MISSING_RESTAURANT_LOCATION"));
    }

    @Test
    void createOrderComputesMultiItemTotalAndRejectsInvalidBody() throws Exception {
        String multiItemPayload = """
                {
                  "restaurant_id": "%s",
                  "items": [
                    {"name": "  Biryani ", "quantity": 2, "unit_price": 125.50},
                    {"name": "Lassi", "quantity": 1, "unit_price": 49.00}
                  ],
                  "dropoff_lat": 12.9750,
                  "dropoff_lng": 77.5980
                }
                """.formatted(restaurant.getId());

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "multi-item-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(multiItemPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.total").value(300.00))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].name").value("Biryani"));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "invalid-body-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurant_id": null,
                                  "items": [],
                                  "dropoff_lat": 95.0,
                                  "dropoff_lng": 190.0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field",
                        containsInAnyOrder("restaurant_id", "items", "dropoff_lat", "dropoff_lng")));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "invalid-item-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurant_id": "%s",
                                  "items": [
                                    {"name": "", "quantity": 0, "unit_price": 0.00}
                                  ]
                                }
                                """.formatted(restaurant.getId())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field",
                        containsInAnyOrder("items[0].name", "items[0].quantity", "items[0].unit_price")));
    }

    @Test
    void enforcesAuthMissingOrderAndRoleIsolationAcrossAllActorTypes() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "no-auth-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/orders/{id}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/orders/{id}", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("ORDER_NOT_FOUND"));

        String createdJson = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "role-isolation-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId = jsonMapper.readValue(createdJson, OrderResponse.class).id();

        String otherRestaurantToken = jwtService.issueToken(UUID.randomUUID(), Role.RESTAURANT);
        String riderToken = jwtService.issueToken(UUID.randomUUID(), Role.RIDER);

        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherRestaurantToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .header("Idempotency-Key", "rider-cant-order")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .header("Idempotency-Key", "admin-cant-order")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));
    }

    @Test
    void concurrentConflictingPayloadsForSameKeyCreateOneOrderAndReturnOne409() throws Exception {
        String key = "concurrent-conflict-key";
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<Integer> first = pool.submit(() -> {
                ready.countDown();
                start.await();
                return mockMvc.perform(post("/api/orders")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                                .header("Idempotency-Key", key)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(orderPayload(restaurant.getId(), 1)))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> second = pool.submit(() -> {
                ready.countDown();
                start.await();
                return mockMvc.perform(post("/api/orders")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                                .header("Idempotency-Key", key)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(orderPayload(restaurant.getId(), 2)))
                        .andReturn().getResponse().getStatus();
            });

            ready.await();
            start.countDown();

            List<Integer> statuses = List.of(first.get(), second.get());
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            assertThat(orderRepository.count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failedRequestDoesNotConsumeIdempotencyKeyAndMalformedBodyReturns400() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", "malformed-body-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{ bad json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MALFORMED_REQUEST_BODY"));

        String key = "retry-after-failure-key";
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(UUID.randomUUID(), 1)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("RESTAURANT_NOT_FOUND"));

        assertThat(idempotencyKeyRepository.count()).isZero();

        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload(restaurant.getId(), 1)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"));

        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(idempotencyKeyRepository.count()).isEqualTo(1);
    }

    private String orderPayload(UUID restaurantId, int qty) {
        return """
                {
                  "restaurant_id": "%s",
                  "items": [
                    {"name": "Paneer Tikka", "quantity": %d, "unit_price": 125.00}
                  ],
                  "dropoff_lat": 12.9750,
                  "dropoff_lng": 77.5980
                }
                """.formatted(restaurantId, qty);
    }
}