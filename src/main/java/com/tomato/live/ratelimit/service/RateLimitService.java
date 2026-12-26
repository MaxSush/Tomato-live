package com.tomato.live.ratelimit.service;

import com.tomato.live.ratelimit.config.RateLimitProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final String KEY_PREFIX = "ratelimit:";

    /**
     * Atomic Redis Lua Token Bucket using Redis server TIME.
     * KEYS[1] = ratelimit:<bucket>:<subjectKey>
     * ARGV[1] = capacity (max tokens)
     * ARGV[2] = refill_per_sec (tokens added per second)
     * ARGV[3] = requested (tokens per request, normally 1)
     * Returns { allowed (1|0), remaining_tokens_floor, retry_after_ms }
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> TOKEN_BUCKET_SCRIPT = new DefaultRedisScript<>(
            """
            local now_parts = redis.call('TIME')
            local now_ms = tonumber(now_parts[1]) * 1000 + math.floor(tonumber(now_parts[2]) / 1000)

            local capacity = tonumber(ARGV[1])
            local refill_per_sec = tonumber(ARGV[2])
            local requested = tonumber(ARGV[3])

            local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local last_ts = tonumber(data[2])

            if tokens == nil or last_ts == nil then
                tokens = capacity
                last_ts = now_ms
            else
                local elapsed_ms = math.max(0, now_ms - last_ts)
                local added = (elapsed_ms / 1000.0) * refill_per_sec
                tokens = math.min(capacity, tokens + added)
            end

            local allowed = 0
            local retry_after_ms = 0

            if tokens >= requested then
                allowed = 1
                tokens = tokens - requested
                local ttl_sec = math.max(60, math.ceil((capacity / refill_per_sec) * 2))
                redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now_ms))
                redis.call('EXPIRE', KEYS[1], ttl_sec)
            else
                local deficit = requested - tokens
                retry_after_ms = math.ceil((deficit / refill_per_sec) * 1000.0)
            end

            return { allowed, math.floor(tokens), retry_after_ms }
            """,
            List.class
    );

    private final StringRedisTemplate redisTemplate;
    private final RateLimitProperties properties;

    public RateLimitService(StringRedisTemplate redisTemplate, RateLimitProperties properties) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    public RateLimitDecision tryConsume(RateLimitBucket bucket, String subjectKey) {
        RateLimitProperties.ResolvedPolicy policy = properties.policyFor(bucket);
        int capacity = Math.max(1, policy.capacity());
        double refillPerSec = Math.max(0.001, policy.refillPerSecond());
        String redisKey = KEY_PREFIX + bucket.keyPrefix() + ":" + subjectKey;

        try {
            List<?> raw = redisTemplate.execute(
                    TOKEN_BUCKET_SCRIPT,
                    List.of(redisKey),
                    Integer.toString(capacity),
                    Double.toString(refillPerSec),
                    "1"
            );

            if (raw.size() < 3) {
                return new RateLimitDecision(true, capacity, capacity, 0L);
            }

            boolean allowed = ((Number) raw.get(0)).longValue() == 1L;
            long remaining = Math.max(0L, ((Number) raw.get(1)).longValue());
            long retryAfterMs = Math.max(0L, ((Number) raw.get(2)).longValue());
            long retryAfterSeconds = allowed ? 0L : Math.max(1L, (long) Math.ceil(retryAfterMs / 1000.0));

            return new RateLimitDecision(allowed, capacity, remaining, retryAfterSeconds);
        } catch (Exception ex) {
            // Fail-open so a transient Redis hiccup never blocks live traffic
            log.warn("Rate limiter failed open for key {}: {}", redisKey, ex.getMessage());
            return new RateLimitDecision(true, capacity, capacity, 0L);
        }
    }
}
