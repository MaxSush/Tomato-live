package com.tomato.live.ratelimit.service;

public record RateLimitDecision(
        boolean allowed,
        int limit,
        long remaining,
        long retryAfterSeconds
) {
}
