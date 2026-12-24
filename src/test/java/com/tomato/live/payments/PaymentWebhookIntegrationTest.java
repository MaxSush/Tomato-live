package com.tomato.live.payments;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.payments.dto.PaymentWebhookResponse;
import com.tomato.live.payments.repository.PaymentWebhookEventRepository;
import com.tomato.live.payments.service.WebhookSignatureVerifier;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PaymentWebhookIntegrationTest extends AbstractIntegrationTest {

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
    private PaymentWebhookEventRepository webhookEventRepository;

    @Autowired
    private WebhookSignatureVerifier signatureVerifier;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JsonMapper jsonMapper;

    private Actor customer;
    private Actor restaurant;
    private String restaurantToken;

    @BeforeEach
    void setUp() {
        cleanDb();
        customer = actorRepository.save(new Actor(
                Role.CUSTOMER, "Asha", "asha@pay.test", "$2a$10$hash", 12.9716, 77.5946
        ));
        restaurant = actorRepository.save(new Actor(
                Role.RESTAURANT, "Spice Garden", "spice@pay.test", "$2a$10$hash", 12.9700, 77.5900
        ));
        restaurantToken = jwtService.issueToken(restaurant.getId(), Role.RESTAURANT);
    }

    @AfterEach
    void cleanDb() {
        webhookEventRepository.deleteAll();
        idempotencyKeyRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        actorRepository.deleteAll();
    }

    @Test
    void validSignedPaymentSucceededWebhookUnlocksRestaurantAcceptedTransition() throws Exception {
        Order order = createPlacedOrder("250.00");

        // Integer JSON amount "250" must match BigDecimal "250.00" via compareTo == 0
        String body = """
                {
                  "id": "evt_pay_001",
                  "type": "payment.succeeded",
                  "data": {
                    "order_id": "%s",
                    "amount": 250
                  }
                }
                """.formatted(order.getId());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.event_id").value("evt_pay_001"));

        // Order remains PLACED with payment_status = SUCCEEDED (Strict Two-Step)
        Order paidOrder = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(paidOrder.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);

        // Restaurant can now transition PLACED -> ACCEPTED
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
    void duplicateEventIdReturns200IdempotentNoOp() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = paymentSucceededBody("evt_dup_001", order.getId(), "250.00");

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(true));

        assertThat(webhookEventRepository.count()).isEqualTo(1);
    }

    @Test
    void validNonSucceededEventRecordsIdempotentlyWithoutUnlockingPayment() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = """
                {
                  "id": "evt_failed_001",
                  "type": "payment.failed",
                  "data": {
                    "order_id": "%s",
                    "amount": 250.00
                  }
                }
                """.formatted(order.getId());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));

        Order stillUnpaid = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(stillUnpaid.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);

        // Restaurant is still blocked from ACCEPTED
        mockMvc.perform(post("/api/orders/{id}/status", order.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error_code").value("PAYMENT_NOT_SUCCEEDED"));
    }

    @Test
    void missingForgedTamperedOrStaleSignaturesReturn401() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = paymentSucceededBody("evt_sec_001", order.getId(), "250.00");

        // Missing header
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        // Forged v1 signature
        String now = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + now + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        // Valid signature for body, then body tampered with an extra space
        String sig = signNow(body);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body + " "))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        // Stale timestamp (older than 300s tolerance)
        String staleTs = String.valueOf(Instant.now().getEpochSecond() - 600);
        String staleSig = "t=" + staleTs + ",v1="
                + signatureVerifier.computeHmacHex(staleTs, body.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", staleSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void mismatchedAmountReturns400AndDoesNotUnlockOrder() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = paymentSucceededBody("evt_bad_amt_001", order.getId(), "199.99");

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("PAYMENT_AMOUNT_MISMATCH"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
        assertThat(webhookEventRepository.existsById("evt_bad_amt_001")).isFalse();
    }

    @Test
    void futureAndMalformedSignaturesReturn401AndUppercaseHexSucceeds() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = paymentSucceededBody("evt_sig_edge_001", order.getId(), "250.00");
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);

        // Future timestamp beyond +300s tolerance
        String futureTs = String.valueOf(Instant.now().getEpochSecond() + 600);
        String futureSig = "t=" + futureTs + ",v1=" + signatureVerifier.computeHmacHex(futureTs, bodyBytes);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", futureSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        // Non-numeric timestamp
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=abc,v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        // Missing v1 segment
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_SIGNATURE"));

        // Valid signature with uppercase hex v1 should succeed
        String nowTs = String.valueOf(Instant.now().getEpochSecond());
        String upperHexSig = "t=" + nowTs + ",v1="
                + signatureVerifier.computeHmacHex(nowTs, bodyBytes).toUpperCase(Locale.ROOT);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", upperHexSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.SUCCEEDED);
    }

    @Test
    void validSignatureWithInvalidPayloadOrUnknownOrderReturns400Or404() throws Exception {
        // Empty body
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(""))
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MALFORMED_REQUEST_BODY"));

        // Malformed JSON body
        String badJson = "{ bad json";
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(badJson))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MALFORMED_REQUEST_BODY"));

        // Blank event id
        String blankId = """
                {"id": "  ", "type": "payment.succeeded"}
                """;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(blankId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(blankId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_PAYLOAD"));

        // payment.succeeded missing data.amount
        String missingAmount = """
                {"id": "evt_no_amt", "type": "payment.succeeded", "data": {"order_id": "%s"}}
                """.formatted(UUID.randomUUID());
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(missingAmount))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(missingAmount))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_WEBHOOK_PAYLOAD"));

        // Unknown order_id -> 404 and event is not recorded
        String unknownOrder = paymentSucceededBody("evt_unknown_order", UUID.randomUUID(), "250.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(unknownOrder))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unknownOrder))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error_code").value("ORDER_NOT_FOUND"));

        assertThat(webhookEventRepository.existsById("evt_unknown_order")).isFalse();
    }

    @Test
    void duplicateNonSucceededEventReturns200DuplicateWithoutUnlocking() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = """
                {
                  "id": "evt_fail_dup_001",
                  "type": "payment.failed",
                  "data": {
                    "order_id": "%s",
                    "amount": 250.00
                  }
                }
                """.formatted(order.getId());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(true));

        assertThat(webhookEventRepository.count()).isEqualTo(1);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void concurrentDuplicatePaymentSucceededEventsProcessOnce() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = paymentSucceededBody("evt_concurrent_001", order.getId(), "250.00");
        String sig = signNow(body);
        int threads = 5;

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try {
            List<Future<PaymentWebhookResponse>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    String json = mockMvc.perform(post("/api/payments/webhook")
                                    .header("X-Signature", sig)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString();
                    return jsonMapper.readValue(json, PaymentWebhookResponse.class);
                }));
            }

            ready.await();
            start.countDown();

            List<PaymentWebhookResponse> responses = new ArrayList<>();
            for (Future<PaymentWebhookResponse> future : futures) {
                responses.add(future.get());
            }

            long nonDuplicates = responses.stream().filter(r -> !r.duplicate()).count();
            long duplicates = responses.stream().filter(PaymentWebhookResponse::duplicate).count();
            assertThat(nonDuplicates).isEqualTo(1);
            assertThat(duplicates).isEqualTo(threads - 1);
            assertThat(webhookEventRepository.count()).isEqualTo(1);
            assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                    .isEqualTo(PaymentStatus.SUCCEEDED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reorderedSignatureHeaderWithTrailingZeroAmountSucceedsAndZeroAmountFails() throws Exception {
        Order order = createPlacedOrder("250.00");
        String body = paymentSucceededBody("evt_reordered_sig_001", order.getId(), "250.000");

        String ts = String.valueOf(Instant.now().getEpochSecond());
        String v1 = signatureVerifier.computeHmacHex(ts, body.getBytes(StandardCharsets.UTF_8));
        String reorderedHeader = "v1=" + v1 + ", t=" + ts;

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", reorderedHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.SUCCEEDED);

        Order secondOrder = createPlacedOrder("250.00");
        String zeroBody = paymentSucceededBody("evt_zero_amt_001", secondOrder.getId(), "0");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signNow(zeroBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zeroBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("PAYMENT_AMOUNT_MISMATCH"));

        assertThat(orderRepository.findById(secondOrder.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    private Order createPlacedOrder(String total) {
        return orderRepository.save(new Order(
                customer.getId(),
                restaurant.getId(),
                new BigDecimal(total),
                "[{\"name\":\"Biryani\",\"quantity\":1,\"unit_price\":" + total + "}]",
                12.9700,
                77.5900,
                12.9716,
                77.5946
        ));
    }

    private String paymentSucceededBody(String eventId, UUID orderId, String amount) {
        return """
                {
                  "id": "%s",
                  "type": "payment.succeeded",
                  "data": {
                    "order_id": "%s",
                    "amount": %s
                  }
                }
                """.formatted(eventId, orderId, amount);
    }

    private String signNow(String body) {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String v1 = signatureVerifier.computeHmacHex(ts, body.getBytes(StandardCharsets.UTF_8));
        return "t=" + ts + ",v1=" + v1;
    }
}