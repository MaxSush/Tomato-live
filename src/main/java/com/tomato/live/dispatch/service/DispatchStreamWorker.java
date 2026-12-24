package com.tomato.live.dispatch.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@Component
public class DispatchStreamWorker {

    public static final String CONSUMER_GROUP = "dispatch-workers";

    private static final Logger log = LoggerFactory.getLogger(DispatchStreamWorker.class);
    private static final int BATCH_SIZE = 20;

    private final StringRedisTemplate redisTemplate;
    private final DispatchService dispatchService;
    private final String consumerName;

    public DispatchStreamWorker(StringRedisTemplate redisTemplate, DispatchService dispatchService) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.consumerName = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Scheduled(fixedDelayString = "${app.dispatch.poll-interval-ms:100}")
    public void pollDispatchStream()
    {
        List<MapRecord<String, Object, Object>> messages;
        try {
            messages = readBatch();
        } catch (Exception ex) {
            if (isNoGroupError(ex)) {
                ensureConsumerGroup();
                return;
            }
            log.warn("Failed to read from Redis dispatch stream: {}", ex.getMessage());
            return;
        }

        if (messages == null || messages.isEmpty()) {
            return;
        }

        for (MapRecord<String, Object, Object> message : messages) {
            try {
                Object rawOrderId = message.getValue().get(DispatchQueuePublisher.FIELD_ORDER_ID);
                if (rawOrderId != null) {
                    UUID orderId = UUID.fromString(rawOrderId.toString());
                    dispatchService.dispatchOrder(orderId);
                }
                redisTemplate.opsForStream().acknowledge(
                        DispatchQueuePublisher.DISPATCH_STREAM_KEY,
                        CONSUMER_GROUP,
                        message.getId()
                );
            } catch (Exception ex) {
                log.error("Error processing dispatch stream message {}: {}", message.getId(), ex.getMessage(), ex);
            }
        }
    }

    public void ensureConsumerGroup() {
        try {
            redisTemplate.execute((RedisCallback<Void>) connection -> {
                connection.streamCommands().xGroupCreate(
                        DispatchQueuePublisher.DISPATCH_STREAM_KEY.getBytes(StandardCharsets.UTF_8),
                        CONSUMER_GROUP,
                        ReadOffset.from("0-0"),
                        true
                );
                return null;
            });
        } catch (Exception ex) {
            if (!isBusyGroupError(ex)) {
                log.debug("Could not create dispatch consumer group: {}", ex.getMessage());
            }
        }
    }

    public boolean isBusyGroupError(Exception ex) {
        return hasMessageContaining(ex, "BUSYGROUP");
    }

    public boolean isNoGroupError(Exception ex) {
        return hasMessageContaining(ex, "NOGROUP");
    }

    public boolean hasMessageContaining(Exception ex, String token) {
        Throwable current = ex;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(token)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    public List<MapRecord<String, Object, Object>> readBatch() {
        return redisTemplate.opsForStream().read(
                Consumer.from(CONSUMER_GROUP, consumerName),
                StreamReadOptions.empty().count(BATCH_SIZE),
                StreamOffset.create(DispatchQueuePublisher.DISPATCH_STREAM_KEY, ReadOffset.lastConsumed())
        );
    }

}
