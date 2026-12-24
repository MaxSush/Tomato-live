package com.tomato.live.dispatch.service;

import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Component
public class DispatchQueuePublisher {

    public static final String DISPATCH_STREAM_KEY = "dispatch:orders";
    public static final String OFFER_DEADLINES_ZSET_KEY = "dispatch:offer_deadlines";
    public static final String FIELD_ORDER_ID = "order_id";

    private final StringRedisTemplate redisTemplate;

    public DispatchQueuePublisher(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public RecordId enqueueOrder(UUID orderId) {
        var record = StreamRecords.string(Map.of(FIELD_ORDER_ID, orderId.toString())).withStreamKey(DISPATCH_STREAM_KEY);
        return redisTemplate.opsForStream().add(record);
    }

    public void registerOfferDeadline(UUID offerId, Instant expiresAt) {
        redisTemplate.opsForZSet().add(
                OFFER_DEADLINES_ZSET_KEY,
                offerId.toString(),
                expiresAt.toEpochMilli()
        );
    }

    public void removeOfferDeadline(UUID offerId) {
        redisTemplate.opsForZSet().remove(OFFER_DEADLINES_ZSET_KEY, offerId.toString());
    }

}
