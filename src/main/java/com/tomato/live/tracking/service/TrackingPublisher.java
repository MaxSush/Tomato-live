package com.tomato.live.tracking.service;

import com.tomato.live.dispatch.service.ActiveOrderCache;
import com.tomato.live.locations.dto.RiderLocationSnapshot;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.tracking.config.TrackingProperties;
import com.tomato.live.tracking.dto.TrackingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class TrackingPublisher {

    public static final String CHANNEL_PREFIX = "order:track:";

    private static final Logger log = LoggerFactory.getLogger(TrackingPublisher.class);
    private static final String SNAPSHOT_PREFIX = "order:track:snapshot:";

    /**
     * Atomically caches and publishes a non-terminal tracking event ONLY if the order
     * has not already entered a terminal state (order:closed:<id> tombstone absent).
     */
    private static final DefaultRedisScript<Long> PUBLISH_IF_OPEN_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('EXISTS', KEYS[2]) == 1 then
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
            redis.call('PUBLISH', ARGV[3], ARGV[1])
            return 1
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;
    private final ActiveOrderCache activeOrderCache;
    private final EtaService etaService;
    private final long snapshotTtlSeconds;

    public TrackingPublisher(
            StringRedisTemplate redisTemplate,
            JsonMapper jsonMapper,
            ActiveOrderCache activeOrderCache,
            EtaService etaService,
            TrackingProperties properties)
    {
        this.redisTemplate = redisTemplate;
        this.jsonMapper = jsonMapper;
        this.activeOrderCache = activeOrderCache;
        this.etaService = etaService;
        this.snapshotTtlSeconds = properties.effectiveSnapshotTtlSeconds();
    }

    public void publishStatusUpdate(Order order, Optional<RiderLocationSnapshot> riderLocation) {
        publishOrderEvent("status_update", order, riderLocation);
    }

    public void publishRiderAssigned(Order order, Optional<RiderLocationSnapshot> riderLocation) {
        publishOrderEvent("rider_assigned", order, riderLocation);
    }

    /**
     * Hot path called on every 5s POST /api/riders/:id/location ping.
     * Strictly Redis-only (SMEMBERS rider:active_orders:<id> + HGETALL order:route:<id>) — zero Postgres hits.
     */
    public void publishRiderLocationUpdate(UUID riderId, double lat, double lng, Instant timestamp)
    {
        Set<String> activeOrderIds = activeOrderCache.getActiveOrderIds(riderId);
        if (activeOrderIds.isEmpty()) {
            return;
        }

        for (String rawOrderId : activeOrderIds)
        {
            UUID orderId;
            try {
                orderId = UUID.fromString(rawOrderId);
            } catch (IllegalArgumentException ex) {
                continue;
            }

            Map<Object, Object> route = activeOrderCache.getOrderRoute(orderId);
            if (route.isEmpty() || !route.containsKey("status")) {
                continue;
            }

            try {
                OrderStatus status = OrderStatus.valueOf(route.get("status").toString());
                if (status != OrderStatus.READY && status != OrderStatus.PICKED_UP) {
                    continue;
                }

                double pickupLat = Double.parseDouble(route.get("pickup_lat").toString());
                double pickupLng = Double.parseDouble(route.get("pickup_lng").toString());
                double dropoffLat = Double.parseDouble(route.get("dropoff_lat").toString());
                double dropoffLng = Double.parseDouble(route.get("dropoff_lng").toString());

                Long etaSeconds = etaService.computeEtaSeconds(
                        status, pickupLat, pickupLng, dropoffLat, dropoffLng, lat, lng);

                TrackingEvent event = new TrackingEvent(
                        "location_update",
                        orderId,
                        status,
                        riderId,
                        lat,
                        lng,
                        etaSeconds,
                        timestamp
                );
                cacheAndPublish(event);
            } catch (Exception ex) {
                log.warn("Failed to publish location tracking update for order {}: {}", orderId, ex.getMessage());
            }
        }
    }

    public Optional<TrackingEvent> getCachedSnapshot(UUID orderId) {
        String raw = redisTemplate.opsForValue().get(snapshotKey(orderId));
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(jsonMapper.readValue(raw, TrackingEvent.class));
        } catch (Exception ex) {
            log.warn("Could not deserialize cached tracking snapshot for order {}: {}", orderId, ex.getMessage());
            return Optional.empty();
        }
    }

    public static String channelName(UUID orderId) {
        return CHANNEL_PREFIX + orderId;
    }

    public static String snapshotKey(UUID orderId) {
        return SNAPSHOT_PREFIX + orderId;
    }

    private void publishOrderEvent(String eventType, Order order, Optional<RiderLocationSnapshot> riderLocation) {
        Double riderLat = riderLocation.map(RiderLocationSnapshot::lat).orElse(null);
        Double riderLng = riderLocation.map(RiderLocationSnapshot::lng).orElse(null);

        Long etaSeconds = etaService.computeEtaSeconds(
                order.getStatus(),
                order.getPickupLat(),
                order.getPickupLng(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                riderLat,
                riderLng
        );

        TrackingEvent event = new TrackingEvent(
                eventType,
                order.getId(),
                order.getStatus(),
                order.getRiderId(),
                riderLat,
                riderLng,
                etaSeconds,
                Instant.now()
        );
        cacheAndPublish(event);
    }

    private void cacheAndPublish(TrackingEvent event) {
        String payload = jsonMapper.writeValueAsString(event);
        String snapshotKey = snapshotKey(event.orderId());
        String channel = channelName(event.orderId());

        if (isTerminal(event.status())) {
            redisTemplate.opsForValue().set(snapshotKey, payload, Duration.ofSeconds(snapshotTtlSeconds));
            redisTemplate.convertAndSend(channel, payload);
            return;
        }

        redisTemplate.execute(
                PUBLISH_IF_OPEN_SCRIPT,
                List.of(snapshotKey, ActiveOrderCache.orderClosedKey(event.orderId())),
                payload,
                Long.toString(snapshotTtlSeconds),
                channel
        );
    }

    private boolean isTerminal(OrderStatus status) {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }

}
