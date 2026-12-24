package com.tomato.live.locations;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.locations.dto.NearbyRider;
import com.tomato.live.locations.dto.RiderLocationSnapshot;
import com.tomato.live.locations.service.LocationService;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LocationsIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private LocationService locationService;

    @Autowired
    private JwtService jwtService;

    @BeforeEach
    @AfterEach
    void flushRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @Test
    void riderCanPingLocationStoresGeoMetadataAnd60sOnlineTtlWithoutDbRow() throws Exception {
        // Notice: riderId does NOT exist in PostgreSQL — proves hot path has zero Postgres hits!
        UUID riderId = UUID.randomUUID();
        String riderToken = jwtService.issueToken(riderId, Role.RIDER);

        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rider_id").value(riderId.toString()))
                .andExpect(jsonPath("$.lat").value(12.9716))
                .andExpect(jsonPath("$.lng").value(77.5946))
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.updated_at").isNotEmpty());

        Long ttl = redisTemplate.getExpire(locationService.onlineKey(riderId.toString()));
        assertThat(ttl).isNotNull().isBetween(1L, 60L);

        RiderLocationSnapshot snapshot = locationService.getRiderLocation(riderId).orElseThrow();
        assertThat(snapshot.online()).isTrue();
        assertThat(snapshot.lat()).isCloseTo(12.9716, within(0.0001));
        assertThat(snapshot.lng()).isCloseTo(77.5946, within(0.0001));
    }

    @Test
    void nearestQueryReturnsDistanceSortedOnlineRidersAndExcludesOutOfRadius() throws Exception {
        UUID closeRider = UUID.randomUUID();
        UUID mediumRider = UUID.randomUUID();
        UUID farRider = UUID.randomUUID();

        // Restaurant reference point: (12.9716, 77.5946)
        ping(closeRider, 12.9720, 77.5946);   // ~0.04 km
        ping(mediumRider, 12.9800, 77.5946);  // ~0.93 km
        ping(farRider, 13.0500, 77.5946);     // ~8.7 km (outside 3 km radius)

        List<NearbyRider> nearby = locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10);

        assertThat(nearby).extracting(NearbyRider::riderId)
                .containsExactly(closeRider, mediumRider);
        assertThat(nearby.get(0).distanceKm()).isLessThan(nearby.get(1).distanceKm());
    }

    @Test
    void silentRiderIsExcludedOnceOnlineTtlExpiresAndLazilyPrunedFromGeo() throws Exception {
        UUID silentRider = UUID.randomUUID();
        UUID activeRider = UUID.randomUUID();

        ping(silentRider, 12.9717, 77.5946); // closer, but will go silent
        ping(activeRider, 12.9750, 77.5946); // slightly farther, stays online

        // Shorten silentRider's real Redis TTL to 150ms to verify actual key expiration
        redisTemplate.expire(locationService.onlineKey(silentRider.toString()), Duration.ofMillis(150));
        Thread.sleep(250);

        List<NearbyRider> nearby = locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10);

        assertThat(nearby).extracting(NearbyRider::riderId)
                .containsExactly(activeRider);

        // Verify silentRider was lazily removed from riders:geo (ZSCORE is null)
        Double geoScore = redisTemplate.opsForZSet().score(LocationService.RIDERS_GEO_KEY, silentRider.toString());
        assertThat(geoScore).isNull();
    }

    @Test
    void rejectsCrossRiderSpoofingNonRiderRolesAndInvalidCoordinates() throws Exception {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        String riderAToken = jwtService.issueToken(riderA, Role.RIDER);
        String customerToken = jwtService.issueToken(UUID.randomUUID(), Role.CUSTOMER);
        String adminToken = jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);

        // Rider A cannot spoof Rider B's location (403)
        mockMvc.perform(post("/api/riders/{id}/location", riderB)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        // Customer cannot ping rider location (403)
        mockMvc.perform(post("/api/riders/{id}/location", riderA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isForbidden());

        // Admin is allowed (200)
        mockMvc.perform(post("/api/riders/{id}/location", riderB)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isOk());

        // Latitude beyond Redis GEO Web Mercator limit returns 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/riders/{id}/location", riderA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 89.0, "lng": 77.5946}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"));
    }

    @Test
    void locationUpdatesReRankRidersAndLimitAppliesAfterFilteringOfflineRiders() throws Exception {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        UUID offlineClosest = UUID.randomUUID();

        ping(riderA, 12.9730, 77.5946);
        ping(riderB, 12.9800, 77.5946);
        assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10))
                .extracting(NearbyRider::riderId)
                .containsExactly(riderA, riderB);

        // Rider B moves closer than Rider A
        ping(riderB, 12.9718, 77.5946);
        assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10))
                .extracting(NearbyRider::riderId)
                .containsExactly(riderB, riderA);

        // Even with limit=1, an expired closest rider must not hide online riderB
        ping(offlineClosest, 12.9716, 77.5946);
        redisTemplate.expire(locationService.onlineKey(offlineClosest.toString()), Duration.ofMillis(100));
        Thread.sleep(200);

        List<NearbyRider> topOne = locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 1);
        assertThat(topOne).extracting(NearbyRider::riderId).containsExactly(riderB);
    }

    @Test
    void getRiderLocationReturnsEmptyWhenUnknownAndMarksOfflineAfterTtlExpiry() throws Exception {
        UUID unknownRider = UUID.randomUUID();
        assertThat(locationService.getRiderLocation(unknownRider)).isEmpty();

        UUID rider = UUID.randomUUID();
        ping(rider, 12.9716, 77.5946);
        redisTemplate.expire(locationService.onlineKey(rider.toString()), Duration.ofMillis(100));
        Thread.sleep(200);

        RiderLocationSnapshot snapshot = locationService.getRiderLocation(rider).orElseThrow();
        assertThat(snapshot.online()).isFalse();
        assertThat(snapshot.lat()).isCloseTo(12.9716, within(0.0001));
    }

    @Test
    void rejectsUnauthenticatedRestaurantRoleInvalidUuidAndInvalidLng() throws Exception {
        UUID riderId = UUID.randomUUID();
        String riderToken = jwtService.issueToken(riderId, Role.RIDER);
        String restaurantToken = jwtService.issueToken(UUID.randomUUID(), Role.RESTAURANT);

        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/riders/not-a-uuid/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("INVALID_PARAMETER"));

        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": null, "lng": 181.0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field", containsInAnyOrder("lat", "lng")));
    }

    @Test
    void rePingRevivesPrunedRiderAndInvalidLimitOrRadiusReturnsEmpty() throws Exception {
        // Empty GEO set and non-positive limit/radius return empty cleanly
        assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10)).isEmpty();
        assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 0.0, 10)).isEmpty();
        assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 0)).isEmpty();

        UUID rider = UUID.randomUUID();
        ping(rider, 12.9718, 77.5946);
        redisTemplate.expire(locationService.onlineKey(rider.toString()), Duration.ofMillis(100));
        Thread.sleep(200);

        // Triggers lazy Lua prune
        assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10)).isEmpty();
        assertThat(redisTemplate.opsForZSet().score(LocationService.RIDERS_GEO_KEY, rider.toString())).isNull();

        // Rider reconnects with fresh ping
        ping(rider, 12.9720, 77.5946);
        List<NearbyRider> revived = locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10);
        assertThat(revived).extracting(NearbyRider::riderId).containsExactly(rider);
    }

    @Test
    void concurrentLocationPingsAndNearestQueriesNeverDropActiveRider() throws Exception {
        UUID activeRider = UUID.randomUUID();
        UUID expiredRider = UUID.randomUUID();

        ping(activeRider, 12.9718, 77.5946);
        ping(expiredRider, 12.9717, 77.5946);
        redisTemplate.expire(locationService.onlineKey(expiredRider.toString()), Duration.ofMillis(100));
        Thread.sleep(200);

        int writers = 4;
        int readers = 4;
        CountDownLatch ready = new CountDownLatch(writers + readers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers + readers);

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                final int worker = w;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < 15; i++) {
                        locationService.updateLocation(activeRider, 12.9718 + worker * 0.0001, 77.5946 + i * 0.00001);
                    }
                    return null;
                }));
            }
            for (int r = 0; r < readers; r++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < 15; i++) {
                        locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10);
                    }
                    return null;
                }));
            }

            ready.await();
            start.countDown();

            for (Future<?> future : futures) {
                future.get();
            }

            assertThat(locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10))
                    .extracting(NearbyRider::riderId)
                    .containsExactly(activeRider);
            assertThat(redisTemplate.opsForZSet().score(LocationService.RIDERS_GEO_KEY, expiredRider.toString()))
                    .isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    private void ping(UUID riderId, double lat, double lng) throws Exception {
        String token = jwtService.issueToken(riderId, Role.RIDER);
        mockMvc.perform(post("/api/riders/{id}/location", riderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": %s, "lng": %s}
                                """.formatted(lat, lng)))
                .andExpect(status().isOk());
    }
}