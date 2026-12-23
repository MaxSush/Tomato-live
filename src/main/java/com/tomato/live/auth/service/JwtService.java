package com.tomato.live.auth.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomato.live.auth.security.ActorPrincipal;
import org.springframework.stereotype.Service;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.security.JwtProperties;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Service
public class JwtService {

    private final byte[] secretBytes;
    private final long expirationSeconds;

    public JwtService(JwtProperties properties)
    {
        byte[] bytes = properties.secret().getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalArgumentException("app.jwt.secret must be at least 32 bytes for HS256");
        }
        this.secretBytes = bytes;
        this.expirationSeconds = properties.expirationSeconds();
    }

    public String issueToken(UUID actorId, Role role)
    {
        return issueToken(actorId, role, expirationSeconds);
    }

    public String issueToken(UUID actorId, Role role, long ttlSeconds)
    {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(actorId.toString())
                .claim("role", role.name())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(ttlSeconds)))
                .build();

        SignedJWT signedJwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            signedJwt.sign(new MACSigner(secretBytes));
            return signedJwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign JWT", ex);
        }
    }

    public Optional<ActorPrincipal> verifyToken(String token)
    {
        try {
            SignedJWT signedJwt = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(signedJwt.getHeader().getAlgorithm())) {
                return Optional.empty();
            }
            if (!signedJwt.verify(new MACVerifier(secretBytes))) {
                return Optional.empty();
            }
            JWTClaimsSet claims = signedJwt.getJWTClaimsSet();
            Date exp = claims.getExpirationTime();
            if (exp == null || !exp.toInstant().isAfter(Instant.now())) {
                return Optional.empty();
            }
            String subject = claims.getSubject();
            String roleClaim = claims.getStringClaim("role");
            if (subject == null || roleClaim == null) {
                return Optional.empty();
            }
            UUID actorId = UUID.fromString(subject);
            Role role = Role.valueOf(roleClaim);
            return Optional.of(new ActorPrincipal(actorId, role));
        }
        catch (ParseException | JOSEException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

}
