package com.tomato.live.ratelimit.config;

import com.tomato.live.ratelimit.service.RateLimitBucket;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.ratelimit")
public record RateLimitProperties(
        Boolean enabled,
        BucketPolicy location,
        BucketPolicy orders,
        BucketPolicy support,
        BucketPolicy auth,
        BucketPolicy defaultBucket
)
{
    public record BucketPolicy(Integer capacity, Double refillPerSecond) {
        public int effectiveCapacity(int fallback) {
            return (capacity != null && capacity > 0) ? capacity : fallback;
        }

        public double effectiveRefillPerSecond(double fallback) {
            return (refillPerSecond != null && refillPerSecond > 0) ? refillPerSecond : fallback;
        }
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public ResolvedPolicy policyFor(RateLimitBucket bucket) {
        return switch (bucket) {
            case LOCATION -> resolve(location, 60, 10.0);
            case ORDERS -> resolve(orders, 120, 20.0);
            case SUPPORT -> resolve(support, 10, 0.5);
            case AUTH -> resolve(auth, 30, 2.0);
            case DEFAULT -> resolve(defaultBucket, 100, 15.0);
        };
    }

    private ResolvedPolicy resolve(BucketPolicy policy, int defaultCap, double defaultRefill) {
        if (policy == null) {
            return new ResolvedPolicy(defaultCap, defaultRefill);
        }
        return new ResolvedPolicy(
                policy.effectiveCapacity(defaultCap),
                policy.effectiveRefillPerSecond(defaultRefill)
        );
    }

    public record ResolvedPolicy(int capacity, double refillPerSecond) {}
}
