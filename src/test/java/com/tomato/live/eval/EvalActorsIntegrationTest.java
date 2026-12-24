package com.tomato.live.eval;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.eval.dto.EvalActorsResponse;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = "app.eval.enabled=true")
class EvalActorsIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private RiderRepository riderRepository;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private LocationService locationService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void cleanDbAndRedis() {
        riderRepository.deleteAll();
        actorRepository.deleteAll();
        flushRedis();
    }

    @AfterEach
    void flushRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @Test
    void seedsRequestedActorsWithExactContractValidTokensAndPersistedCapacity() throws Exception {
        String responseJson = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 3,
                                  "restaurants": 2,
                                  "customers": 2,
                                  "near": {"lat": 12.9716, "lng": 77.5946},
                                  "rider_capacity": 3
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(3)))
                .andExpect(jsonPath("$.restaurants", hasSize(2)))
                .andExpect(jsonPath("$.customers", hasSize(2)))
                .andExpect(jsonPath("$.riders[0].id").isNotEmpty())
                .andExpect(jsonPath("$.riders[0].token").isNotEmpty())
                .andExpect(jsonPath("$.riders[0].capacity").value(3))
                .andExpect(jsonPath("$.restaurants[0].id").isNotEmpty())
                .andExpect(jsonPath("$.restaurants[0].token").isNotEmpty())
                .andExpect(jsonPath("$.restaurants[0].capacity").doesNotExist())
                .andExpect(jsonPath("$.customers[0].id").isNotEmpty())
                .andExpect(jsonPath("$.customers[0].token").isNotEmpty())
                .andExpect(jsonPath("$.customers[0].capacity").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        EvalActorsResponse response = jsonMapper.readValue(responseJson, EvalActorsResponse.class);
        var firstRider = response.riders().getFirst();

        var nearbyRiders = locationService.findNearestOnlineRiders(12.9716, 77.5946, 3.0, 10);
        assertThat(nearbyRiders).hasSize(3);
        assertThat(nearbyRiders.getFirst().riderId()).isEqualTo(firstRider.id());

        // Verify all riders persisted with requested capacity and active_orders = 0
        for (var riderDto : response.riders()) {
            Rider savedRider = riderRepository.findById(riderDto.id()).orElseThrow();
            assertThat(savedRider.getCapacity()).isEqualTo(3);
            assertThat(savedRider.getActiveOrders()).isZero();

            Actor riderActor = actorRepository.findById(riderDto.id()).orElseThrow();
            assertThat(riderActor.getRole()).isEqualTo(Role.RIDER);
            assertThat(riderActor.getEmail()).isNotBlank();
            assertThat(riderActor.getPasswordHash()).isNotBlank();
            assertThat(riderActor.getLat()).isCloseTo(12.9716, within(0.05));
            assertThat(riderActor.getLng()).isCloseTo(77.5946, within(0.05));
        }

        // Verify restaurants & customers persisted with distinct jittered coordinates near requested location
        List<Actor> savedRestaurants = response.restaurants().stream()
                .map(r -> actorRepository.findById(r.id()).orElseThrow())
                .toList();
        assertThat(savedRestaurants).allSatisfy(restaurant -> {
            assertThat(restaurant.getRole()).isEqualTo(Role.RESTAURANT);
            assertThat(restaurant.getLat()).isCloseTo(12.9716, within(0.05));
            assertThat(restaurant.getLng()).isCloseTo(77.5946, within(0.05));
        });
        assertThat(savedRestaurants.get(0).getLat()).isNotEqualTo(savedRestaurants.get(1).getLat());

        Actor savedCustomer = actorRepository.findById(response.customers().getFirst().id()).orElseThrow();
        assertThat(savedCustomer.getRole()).isEqualTo(Role.CUSTOMER);
        assertThat(savedCustomer.getLat()).isCloseTo(12.9716, within(0.05));
        assertThat(savedCustomer.getLng()).isCloseTo(77.5946, within(0.05));

        // Verify issued tokens authenticate properly for each role
        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + response.riders().getFirst().token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RIDER"));

        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + response.restaurants().getFirst().token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RESTAURANT"));

        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + response.customers().getFirst().token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    void defaultsRiderCapacityTo2WhenOmittedOrNull() throws Exception {
        String responseJson = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 1,
                                  "restaurants": 0,
                                  "customers": 0,
                                  "near": {"lat": 12.9716, "lng": 77.5946},
                                  "rider_capacity": null
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andReturn().getResponse().getContentAsString();

        EvalActorsResponse response = jsonMapper.readValue(responseJson, EvalActorsResponse.class);
        Rider savedRider = riderRepository.findById(response.riders().getFirst().id()).orElseThrow();
        assertThat(savedRider.getCapacity()).isEqualTo(2);
    }

    @Test
    void usesDefaultCoordinatesAndZeroCountsWhenNearAndCountsAreOmitted() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(0)))
                .andExpect(jsonPath("$.restaurants", hasSize(0)))
                .andExpect(jsonPath("$.customers", hasSize(0)));

        assertThat(actorRepository.count()).isZero();

        String responseJson = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 1,
                                  "restaurants": 1,
                                  "customers": 1
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(1)))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andReturn().getResponse().getContentAsString();

        EvalActorsResponse response = jsonMapper.readValue(responseJson, EvalActorsResponse.class);
        Actor restaurant = actorRepository.findById(response.restaurants().getFirst().id()).orElseThrow();
        assertThat(restaurant.getLat()).isCloseTo(12.9716, within(0.05));
        assertThat(restaurant.getLng()).isCloseTo(77.5946, within(0.05));
    }

    @Test
    void supportsRepeatedSeedingCallsWithoutEmailCollisions() throws Exception {
        String payload = """
                {
                  "riders": 2,
                  "restaurants": 1,
                  "customers": 1,
                  "near": {"lat": 12.9716, "lng": 77.5946}
                }
                """;

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(2)));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(2)));

        assertThat(actorRepository.count()).isEqualTo(8);
        assertThat(riderRepository.count()).isEqualTo(4);
    }

    @Test
    void rejectsInvalidCountsAndCoordinatesWithUnified400() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": -1,
                                  "restaurants": 1,
                                  "customers": 1,
                                  "near": {"lat": 120.0, "lng": 77.5946},
                                  "rider_capacity": 0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field",
                        containsInAnyOrder("riders", "near.lat", "rider_capacity")));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 1,
                                  "near": {"lat": null, "lng": 200.0}
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field",
                        containsInAnyOrder("near.lat", "near.lng")));
    }

    @Test
    void clampsJitteredCoordinatesAtLatLngBoundaries() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 4,
                                  "restaurants": 2,
                                  "customers": 2,
                                  "near": {"lat": -90.0, "lng": -180.0}
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(4)));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 4,
                                  "restaurants": 2,
                                  "customers": 2,
                                  "near": {"lat": 90.0, "lng": 180.0}
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(4)));

        List<Actor> allActors = actorRepository.findAll();
        assertThat(allActors).hasSize(16);
        assertThat(allActors).allSatisfy(actor -> {
            assertThat(actor.getLat()).isBetween(-90.0, 90.0);
            assertThat(actor.getLng()).isBetween(-180.0, 180.0);
        });
    }
}