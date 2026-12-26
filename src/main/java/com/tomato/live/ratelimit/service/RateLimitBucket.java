package com.tomato.live.ratelimit.service;

public enum RateLimitBucket {
    LOCATION("location"),
    ORDERS("orders"),
    SUPPORT("support"),
    AUTH("auth"),
    DEFAULT("default");

    private final String keyPrefix;

    RateLimitBucket(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public String keyPrefix() {
        return keyPrefix;
    }
}
