package com.tomato.live.tracking.service;

import com.tomato.live.dispatch.config.DispatchProperties;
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
import java.util.*;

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
    private final BatchRoutePlanner batchRoutePlanner;
    private final DispatchProperties dispatchProperties;
    private final long snapshotTtlSeconds;

    public TrackingPublisher(
            StringRedisTemplate redisTemplate,
            JsonMapper jsonMapper,
            ActiveOrderCache activeOrderCache,
            EtaService etaService, BatchRoutePlanner batchRoutePlanner, DispatchProperties dispatchProperties,
            TrackingProperties properties)
    {
        this.redisTemplate = redisTemplate;
        this.jsonMapper = jsonMapper;
        this.activeOrderCache = activeOrderCache;
        this.etaService = etaService;
        this.batchRoutePlanner = batchRoutePlanner;
        this.dispatchProperties = dispatchProperties;
        this.snapshotTtlSeconds = properties.effectiveSnapshotTtlSeconds();
    }

    public void publishStatusUpdate(Order order, Optional<RiderLocationSnapshot> riderLocation) {
        Instant now = Instant.now();
        publishOrderEvent("status_update", order, riderLocation, now);

        // Immediately refresh any sibling active order's ETA on PICKED_UP / DELIVERED / CANCELLED
        if (dispatchProperties.isBatchingEnabled()
                && order.getRiderId() != null
                && riderLocation.isPresent()
                && (order.getStatus() == OrderStatus.PICKED_UP
                || order.getStatus() == OrderStatus.DELIVERED
                || order.getStatus() == OrderStatus.CANCELLED)) {
            RiderLocationSnapshot loc = riderLocation.get();
            refreshActiveOrdersExcluding(order.getRiderId(), order.getId(), loc.lat(), loc.lng(), now);
        }
    }

    public void publishRiderAssigned(Order order, Optional<RiderLocationSnapshot> riderLocation) {
        Instant now = Instant.now();
        publishOrderEvent("rider_assigned", order, riderLocation, now);

        // Symmetric UX: when Rider A holding Order #1 accepts Order #2, immediately refresh Order #1's ETA
        if (dispatchProperties.isBatchingEnabled()
                && order.getRiderId() != null
                && riderLocation.isPresent()) {
            RiderLocationSnapshot loc = riderLocation.get();
            refreshActiveOrdersExcluding(order.getRiderId(), order.getId(), loc.lat(), loc.lng(), now);
        }
    }

    /**
     * Hot path called on every 5s POST /api/riders/:id/location ping.
     * Strictly Redis-only (SMEMBERS rider:active_orders:<id> + HGETALL order:route:<id>) — zero Postgres hits.
     */
    public void publishRiderLocationUpdate(UUID riderId, double lat, double lng, Instant timestamp)
    {
        publishLocationForActiveOrders(riderId, null, lat, lng, timestamp);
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

    private void refreshActiveOrdersExcluding(UUID riderId, UUID excludedOrderId, double lat, double lng, Instant timestamp) {
        publishLocationForActiveOrders(riderId, excludedOrderId, lat, lng, timestamp);
    }

    private void publishLocationForActiveOrders(UUID riderId, UUID excludedOrderId, double lat, double lng, Instant timestamp) {
        List<BatchRoutePlanner.RouteOrder> activeRoutes = loadActiveRoutesFromRedis(riderId);
        if (activeRoutes.isEmpty()) {
            return;
        }
        // Sequential Stop 1 -> Stop 2 ETA when batching is enabled and rider holds exactly 2 active orders
        if (dispatchProperties.isBatchingEnabled() && activeRoutes.size() == 2) {
            BatchRoutePlanner.BatchPlan plan = batchRoutePlanner.plan(lat, lng, activeRoutes.get(0), activeRoutes.get(1));
            for (BatchRoutePlanner.RouteOrder route : activeRoutes) {
                if (route.orderId().equals(excludedOrderId)) {
                    continue;
                }
                TrackingEvent event = new TrackingEvent(
                        "location_update",
                        route.orderId(),
                        route.status(),
                        riderId,
                        lat,
                        lng,
                        plan.etaFor(route.orderId()),
                        timestamp
                );
                cacheAndPublish(event);
            }
            return;
        }

        for (BatchRoutePlanner.RouteOrder route : activeRoutes) {
            if (route.orderId().equals(excludedOrderId)) {
                continue;
            }
            Long etaSeconds = etaService.computeEtaSeconds(
                    route.status(),
                    route.pickupLat(),
                    route.pickupLng(),
                    route.dropoffLat(),
                    route.dropoffLng(),
                    lat,
                    lng
            );
            TrackingEvent event = new TrackingEvent(
                    "location_update",
                    route.orderId(),
                    route.status(),
                    riderId,
                    lat,
                    lng,
                    etaSeconds,
                    timestamp
            );
            cacheAndPublish(event);
        }
    }

    private void publishOrderEvent(String eventType, Order order, Optional<RiderLocationSnapshot> riderLocation, Instant timestamp) {
        Double riderLat = riderLocation.map(RiderLocationSnapshot::lat).orElse(null);
        Double riderLng = riderLocation.map(RiderLocationSnapshot::lng).orElse(null);

        Long etaSeconds = computeBatchAwareEta(order, riderLat, riderLng);

        TrackingEvent event = new TrackingEvent(
                eventType,
                order.getId(),
                order.getStatus(),
                order.getRiderId(),
                riderLat,
                riderLng,
                etaSeconds,
                timestamp
        );
        cacheAndPublish(event);
    }

    private Long computeBatchAwareEta(Order order, Double riderLat, Double riderLng) {
        if (dispatchProperties.isBatchingEnabled()
                && order.getRiderId() != null
                && riderLat != null
                && riderLng != null
                && (order.getStatus() == OrderStatus.READY || order.getStatus() == OrderStatus.PICKED_UP))
        {
            List<BatchRoutePlanner.RouteOrder> activeRoutes = loadActiveRoutesFromRedis(order.getRiderId());
            if (activeRoutes.size() == 2) {
                BatchRoutePlanner.RouteOrder current = BatchRoutePlanner.RouteOrder.from(order);
                BatchRoutePlanner.RouteOrder sibling = activeRoutes.stream()
                        .filter(r -> !r.orderId().equals(order.getId()))
                        .findFirst()
                        .orElse(null);
                if (sibling != null) {
                    BatchRoutePlanner.BatchPlan plan = batchRoutePlanner.plan(riderLat, riderLng, sibling, current);
                    return plan.etaFor(order.getId());
                }
            }
        }

        return etaService.computeEtaSeconds(
                order.getStatus(),
                order.getPickupLat(),
                order.getPickupLng(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                riderLat,
                riderLng
        );
    }

    private List<BatchRoutePlanner.RouteOrder> loadActiveRoutesFromRedis(UUID riderId) {
        Set<String> activeOrderIds = activeOrderCache.getActiveOrderIds(riderId);
        if (activeOrderIds.isEmpty()) {
            return List.of();
        }

        List<BatchRoutePlanner.RouteOrder> routes = new ArrayList<>(activeOrderIds.size());
        for (String rawOrderId : activeOrderIds) {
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
                routes.add(new BatchRoutePlanner.RouteOrder(
                        orderId,
                        status,
                        Double.parseDouble(route.get("pickup_lat").toString()),
                        Double.parseDouble(route.get("pickup_lng").toString()),
                        Double.parseDouble(route.get("dropoff_lat").toString()),
                        Double.parseDouble(route.get("dropoff_lng").toString())
                ));
            } catch (Exception ex) {
                log.warn("Failed to parse cached route for order {}: {}", orderId, ex.getMessage());
            }
        }
        return routes;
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
