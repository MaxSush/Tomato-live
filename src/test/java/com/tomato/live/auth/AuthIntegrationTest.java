package com.tomato.live.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomato.live.auth.dto.TokenResponse;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.security.JwtProperties;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.support.AbstractIntegrationTest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class AuthIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private RiderRepository riderRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JwtProperties jwtProperties;

    @BeforeEach
    void cleanDb() {
        riderRepository.deleteAll();
        actorRepository.deleteAll();
    }

    @Test
    void registerRiderPersistsActorAndRiderCapacityAndAllowsAuthenticatedMe() throws Exception {
        String responseJson = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "role": "RIDER",
                                  "name": "Ravi Rider",
                                  "email": "ravi@tomato.test",
                                  "password": "secret123",
                                  "rider_capacity": 3
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.role").value("RIDER"))
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        TokenResponse registered = jsonMapper.readValue(responseJson, TokenResponse.class);
        Rider savedRider = riderRepository.findById(registered.id()).orElseThrow();
        assertThat(savedRider.getCapacity()).isEqualTo(3);
        assertThat(savedRider.getActiveOrders()).isZero();

        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + registered.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(registered.id().toString()))
                .andExpect(jsonPath("$.role").value("RIDER"))
                .andExpect(jsonPath("$.email").value("ravi@tomato.test"));
    }

    @Test
    void registerAdminIsBlockedWith403() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "role": "ADMIN",
                                  "name": "Root Admin",
                                  "email": "admin@tomato.test",
                                  "password": "secret123"
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("ADMIN_REGISTRATION_FORBIDDEN"));
    }

    @Test
    void registerRiderWithNullCapacityReturns201AndDefaultsToTwo() throws Exception {
        String responseJson = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "role": "RIDER",
                                  "name": "Default Cap Rider",
                                  "email": "rider-null-cap@tomato.test",
                                  "password": "secret123",
                                  "rider_capacity": null,
                                  "lat": null,
                                  "lng": null
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("RIDER"))
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        TokenResponse registered = jsonMapper.readValue(responseJson, TokenResponse.class);
        Rider savedRider = riderRepository.findById(registered.id()).orElseThrow();
        assertThat(savedRider.getCapacity()).isEqualTo(2);
        assertThat(savedRider.getActiveOrders()).isZero();
    }

    @Test
    void loginIssuesValidTokenAndRejectsWrongPassword() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "role": "CUSTOMER",
                                  "name": "Asha",
                                  "email": "asha@tomato.test",
                                  "password": "password123"
                                }
                                """))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "asha@tomato.test",
                                  "password": "password123"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("CUSTOMER"))
                .andExpect(jsonPath("$.token").isNotEmpty());

        mockMvc.perform(post("/api/auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "asha@tomato.test",
                                  "password": "wrong-password"
                                }
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void missingTamperedOrExpiredTokenReturnsUnified401() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.path").value("/api/auth/me"));

        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not.a.valid.jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));

        String expiredToken = jwtService.issueToken(UUID.randomUUID(), Role.CUSTOMER, -10);
        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));
    }

    @Test
    void rbacBlocksCustomerFromAdminEndpointWith403AndAllowsAdmin() throws Exception {
        String customerToken = jwtService.issueToken(UUID.randomUUID(), Role.CUSTOMER);
        String adminToken = jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);

        mockMvc.perform(get("/api/auth/actors")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error_code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.path").value("/api/auth/actors"));

        mockMvc.perform(get("/api/auth/actors")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }

    @Test
    void invalidRegisterPayloadAndMalformedJsonReturnUnified400() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "role": "RIDER",
                                  "name": "",
                                  "email": "not-an-email",
                                  "password": "123",
                                  "rider_capacity": 0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field",
                        containsInAnyOrder("name", "email", "password", "rider_capacity")));

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{ broken json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("MALFORMED_REQUEST_BODY"));
    }

    @Test
    void unsupportedHttpMethodReturnsUnified405() throws Exception {
        mockMvc.perform(get("/api/auth/register"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error_code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void signedTokenMissingSubjectOrRoleReturns401() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .expirationTime(Date.from(Instant.now().plusSeconds(60)))
                .build();
        SignedJWT missingClaimsJwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        missingClaimsJwt.sign(new MACSigner(jwtProperties.secret().getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + missingClaimsJwt.serialize()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error_code").value("UNAUTHORIZED"));
    }

}
