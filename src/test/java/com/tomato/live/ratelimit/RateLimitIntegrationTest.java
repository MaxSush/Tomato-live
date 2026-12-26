package com.tomato.live.ratelimit;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.ratelimit.config.RateLimitProperties;
import com.tomato.live.ratelimit.service.RateLimitBucket;
import com.tomato.live.ratelimit.service.RateLimitDecision;
import com.tomato.live.ratelimit.service.RateLimitService;
import com.tomato.live.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
        "app.ratelimit.enabled=true",
        "app.eval.enabled=true",
        "app.ratelimit.location.capacity=2",
        "app.ratelimit.location.refill-per-second=2.0",
        "app.ratelimit.orders.capacity=3",
        "app.ratelimit.orders.refill-per-second=0.1",
        "app.ratelimit.default-bucket.capacity=2",
        "app.ratelimit.default-bucket.refill-per-second=0.1",
        "app.ratelimit.auth.capacity=2",
        "app.ratelimit.auth.refill-per-second=0.1"
})
class RateLimitIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private RateLimitProperties rateLimitProperties;
    @Autowired private StringRedisTemplate redisTemplate;

    @BeforeEach
    @AfterEach
    void flushRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @Test
    void throttlesBurstPerJwtSubWith429UnifiedEnvelopeAndIsolatesOtherUsers() throws Exception {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        String riderAToken = jwtService.issueToken(riderA, Role.RIDER);
        String riderBToken = jwtService.issueToken(riderB, Role.RIDER);

        // ORDERS bucket capacity = 3 -> first 3 GET /offers calls pass with decrementing Remaining header
        for (int remaining = 2; remaining >= 0; remaining--) {
            mockMvc.perform(get("/api/riders/{id}/offers", riderA)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderAToken))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Limit", "3"))
                    .andExpect(header().string("X-RateLimit-Remaining", Integer.toString(remaining)));
        }

        // 4th call for Rider A immediately returns 429 Too Many Requests in unified ApiErrorResponse
        mockMvc.perform(get("/api/riders/{id}/offers", riderA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderAToken))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Limit", "3"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(header().string("Retry-After", matchesPattern("^[1-9]\\d*$")))
                .andExpect(jsonPath("$.error_code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.path").value("/api/riders/" + riderA + "/offers"));

        // Rider B (different JWT sub) has an independent bucket and succeeds
        mockMvc.perform(get("/api/riders/{id}/offers", riderB)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderBToken))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Remaining", "2"));
    }

    @Test
    void refillsTokensOverTimeAfterBurstExhaustion() throws Exception {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.issueToken(riderId, Role.RIDER);
        String body = """
                {"lat": 12.9716, "lng": 77.5946}
                """;

        // LOCATION bucket: capacity = 2, refill = 2.0 tokens/sec (1 token every 500ms)
        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Remaining", "1"));

        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Remaining", "0"));

        // Immediately exhausted -> 429
        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests());

        // Wait 600ms (> 500ms refill interval) -> 1 token refilled -> succeeds
        Thread.sleep(600);

        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    @Test
    void exemptEndpointsNeverReturn429UnderBurstTraffic() throws Exception {
        // 1. /actuator/health (6 calls > any bucket cap)
        for (int i = 0; i < 6; i++) {
            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("X-RateLimit-Limit"));
        }

        // 2. /docs and /v3/api-docs
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/docs"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().doesNotExist("X-RateLimit-Limit"));
            mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("X-RateLimit-Limit"));
        }

        // 3. /api/payments/webhook (even invalid signature returns 401, never 429)
        for (int i = 0; i < 6; i++) {
            mockMvc.perform(post("/api/payments/webhook")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist("X-RateLimit-Limit"));
        }

        // 4. /api/eval/actors
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/eval/actors")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"riders": 0, "restaurants": 0, "customers": 0}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("X-RateLimit-Limit"));
        }
    }

    @Test
    void unauthenticatedProtectedRequestsStillReturn401Not429() throws Exception {
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/api/orders/{id}", UUID.randomUUID()))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));
        }
    }

    @Test
    void authEndpointsAreThrottledByClientIpAndIsolatedAcrossIps() throws Exception {
        String body = """
                {"email": "nobody@tomato.test", "password": "wrong"}
                """;

        // AUTH bucket: capacity = 2, refill = 0.1/s
        for (int remaining = 1; remaining >= 0; remaining--) {
            mockMvc.perform(post("/api/auth/token")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("X-RateLimit-Limit", "2"))
                    .andExpect(header().string("X-RateLimit-Remaining", Integer.toString(remaining)));
        }

        // 3rd attempt from the same IP hits 429 RATE_LIMIT_EXCEEDED
        mockMvc.perform(post("/api/auth/token")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.10");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(header().string("Retry-After", matchesPattern("^[1-9]\\d*$")))
                .andExpect(jsonPath("$.error_code").value("RATE_LIMIT_EXCEEDED"));

        // Different IP gets its own independent AUTH bucket
        mockMvc.perform(post("/api/auth/token")
                        .with(req -> {
                            req.setRemoteAddr("203.0.113.20");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-RateLimit-Remaining", "1"));
    }

    @Test
    void bucketsAreIsolatedPerEndpointGroupAndAcceptRoutesIntoOrdersBucket() throws Exception {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.issueToken(riderId, Role.RIDER);
        String locBody = """
                {"lat": 12.9716, "lng": 77.5946}
                """;

        // Exhaust LOCATION bucket (capacity = 2)
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/riders/{id}/location", riderId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(locBody))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(locBody))
                .andExpect(status().isTooManyRequests());

        // ORDERS bucket (capacity = 3) for the exact same rider is unaffected
        mockMvc.perform(get("/api/riders/{id}/offers", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Limit", "3"))
                .andExpect(header().string("X-RateLimit-Remaining", "2"));

        // POST /offers/{offerId}/accept also shares ORDERS bucket (Remaining: 2 -> 1)
        mockMvc.perform(post("/api/riders/{id}/offers/{offerId}/accept", riderId, UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-RateLimit-Limit", "3"))
                .andExpect(header().string("X-RateLimit-Remaining", "1"));

        // SUPPORT path maps to SUPPORT bucket (application.yaml capacity = 10)
        mockMvc.perform(get("/api/support/ask")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().is(not(429)))
                .andExpect(header().string("X-RateLimit-Limit", "10"))
                .andExpect(header().string("X-RateLimit-Remaining", "9"));
    }

    @Test
    void concurrentBurstStrictlyEnforcesTokenBucketCapacityAtomically() throws Exception {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.issueToken(riderId, Role.RIDER);
        int threads = 10;

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());

        Callable<Void> callOffers = () -> {
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            int code = mockMvc.perform(get("/api/riders/{id}/offers", riderId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                    .andReturn()
                    .getResponse()
                    .getStatus();
            statuses.add(code);
            return null;
        };

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(callOffers));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        // ORDERS bucket capacity = 3 -> exactly 3 succeed (200), remaining 7 throttled (429)
        assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(3);
        assertThat(statuses.stream().filter(s -> s == 429).count()).isEqualTo(threads - 3);
    }

    @Test
    void defaultBucketAppliesToUnmappedRoutesAndSwaggerUiRemainsExempt() throws Exception {
        // /swagger-ui/** must stay exempt
        for (int i = 0; i < 4; i++) {
            mockMvc.perform(get("/swagger-ui/index.html"))
                    .andExpect(status().is(not(429)))
                    .andExpect(header().doesNotExist("X-RateLimit-Limit"));
        }

        UUID userId = UUID.randomUUID();
        String token = jwtService.issueToken(userId, Role.CUSTOMER);

        // DEFAULT bucket capacity = 2; /api/ordersfoo must NOT match /api/orders prefix
        mockMvc.perform(get("/api/ordersfoo")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "1"));

        mockMvc.perform(get("/api/unmapped-endpoint")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"));

        mockMvc.perform(get("/api/unmapped-endpoint")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error_code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void setsPositiveTtlOnRedisKeysAndFailsOpenWhenRedisThrows() throws Exception {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.issueToken(riderId, Role.RIDER);

        mockMvc.perform(get("/api/riders/{id}/offers", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());

        Long ttlSeconds = redisTemplate.getExpire("ratelimit:orders:" + riderId, TimeUnit.SECONDS);
        assertThat(ttlSeconds).isNotNull().isGreaterThanOrEqualTo(1L);

        // Simulated Redis outage must fail open without throwing
        StringRedisTemplate failingRedis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new RuntimeException("Simulated Redis outage");
            }
        };
        RateLimitService resilientService = new RateLimitService(failingRedis, rateLimitProperties);

        RateLimitDecision decision = resilientService.tryConsume(RateLimitBucket.ORDERS, riderId.toString());
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.limit()).isEqualTo(3);
        assertThat(decision.remaining()).isEqualTo(3L);
        assertThat(decision.retryAfterSeconds()).isZero();
    }
}