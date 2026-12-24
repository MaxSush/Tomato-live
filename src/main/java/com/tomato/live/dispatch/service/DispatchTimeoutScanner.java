package com.tomato.live.dispatch.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Component
public class DispatchTimeoutScanner {

    private static final Logger log = LoggerFactory.getLogger(DispatchTimeoutScanner.class);
    private static final long MAX_BATCH = 100L;

    private final StringRedisTemplate redisTemplate;
    private final DispatchOfferService dispatchOfferService;

    public DispatchTimeoutScanner(StringRedisTemplate redisTemplate, DispatchOfferService dispatchOfferService) {
        this.redisTemplate = redisTemplate;
        this.dispatchOfferService = dispatchOfferService;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.timeout-scan-interval-ms:500}")
    public void scanExpiredOffers() {
        double nowMillis = Instant.now().toEpochMilli();
        Set<String> dueOfferIds = redisTemplate.opsForZSet().rangeByScore(
                DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY,
                Double.NEGATIVE_INFINITY,
                nowMillis,
                0,
                MAX_BATCH
        );

        if (dueOfferIds == null || dueOfferIds.isEmpty()) {
            return;
        }

        for (String rawOfferId : dueOfferIds) {
            UUID offerId;
            try {
                offerId = UUID.fromString(rawOfferId);
            } catch (IllegalArgumentException ex) {
                log.warn("Removing malformed non-UUID member '{}' from {}",
                        rawOfferId, DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY);
                redisTemplate.opsForZSet().remove(DispatchQueuePublisher.OFFER_DEADLINES_ZSET_KEY, rawOfferId);
                continue;
            }

            try {
                dispatchOfferService.expireOfferIfTimedOut(offerId);
            } catch (Exception ex) {
                log.warn("Error expiring offer {}: {}", offerId, ex.getMessage());
            }
        }
    }
}
