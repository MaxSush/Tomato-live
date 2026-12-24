package com.tomato.live.dispatch.service;

import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class ActiveOrderCache {

    private static final String RIDER_ACTIVE_ORDERS_PREFIX = "rider:active_orders:";
    private static final String ORDER_ROUTE_PREFIX = "order:route:";
    private static final String ORDER_CLOSED_PREFIX = "order:closed:";
    private static final String CLOSED_TOMBSTONE_TTL_SECONDS = "60";

    /**
     * Atomically upserts active-order tracking state with two guarantees:
     * 1. Never resurrects an order that has a terminal tombstone (order:closed:&lt;id&gt;).
     * 2. Monotonic status transitions only (absent -> READY/PICKED_UP, or READY -> PICKED_UP;
     *    a stale READY snapshot can never downgrade PICKED_UP back to READY).
     */
    private static final DefaultRedisScript<Long> UPSERT_ACTIVE_ORDER_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('EXISTS', KEYS[3]) == 1 then
                return 0
            end
            redis.call('SADD', KEYS[1], ARGV[1])
            local existing = redis.call('HGET', KEYS[2], 'status')
            if (not existing) or (existing == 'READY' and ARGV[2] == 'PICKED_UP') then
                redis.call('HSET', KEYS[2],
                    'status', ARGV[2],
                    'pickup_lat', ARGV[3],
                    'pickup_lng', ARGV[4],
                    'dropoff_lat', ARGV[5],
                    'dropoff_lng', ARGV[6])
            end
            return 1
            """,
            Long.class
    );

    /**
     * Atomically removes active-order tracking state and writes a short-TTL terminal tombstone
     * so no concurrent sweeper tick or out-of-order afterCommit callback can resurrect it.
     */
    private static final DefaultRedisScript<Long> REMOVE_ACTIVE_ORDER_SCRIPT = new DefaultRedisScript<>(
            """
            if #KEYS == 3 then
                redis.call('SREM', KEYS[1], ARGV[1])
                redis.call('DEL', KEYS[2])
                redis.call('SET', KEYS[3], '1', 'EX', ARGV[2])
            else
                redis.call('DEL', KEYS[1])
                redis.call('SET', KEYS[2], '1', 'EX', ARGV[1])
            end
            return 1
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    public ActiveOrderCache(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void addActiveOrder(UUID riderId, Order order) {
        upsertActiveOrder(riderId, order);
    }

    public void rehydrateActiveOrder(UUID riderId, Order order) {
        upsertActiveOrder(riderId, order);
    }

    public void upsertActiveOrder(UUID riderId, Order order) {
        if (riderId == null || order == null
                || (order.getStatus() != OrderStatus.READY && order.getStatus() != OrderStatus.PICKED_UP)) {
            return;
        }
        redisTemplate.execute(
                UPSERT_ACTIVE_ORDER_SCRIPT,
                List.of(
                        riderActiveOrdersKey(riderId),
                        orderRouteKey(order.getId()),
                        orderClosedKey(order.getId())
                ),
                order.getId().toString(),
                order.getStatus().name(),
                Double.toString(order.getPickupLat()),
                Double.toString(order.getPickupLng()),
                Double.toString(order.getDropoffLat()),
                Double.toString(order.getDropoffLng())
        );
    }

    public void removeActiveOrder(UUID riderId, UUID orderId) {
        if (riderId != null) {
            redisTemplate.execute(
                    REMOVE_ACTIVE_ORDER_SCRIPT,
                    List.of(
                            riderActiveOrdersKey(riderId),
                            orderRouteKey(orderId),
                            orderClosedKey(orderId)
                    ),
                    orderId.toString(),
                    CLOSED_TOMBSTONE_TTL_SECONDS
            );
        } else {
            redisTemplate.execute(
                    REMOVE_ACTIVE_ORDER_SCRIPT,
                    List.of(
                            orderRouteKey(orderId),
                            orderClosedKey(orderId)
                    ),
                    CLOSED_TOMBSTONE_TTL_SECONDS
            );
        }
    }

    public Set<String> getActiveOrderIds(UUID riderId) {
        Set<String> members = redisTemplate.opsForSet().members(riderActiveOrdersKey(riderId));
        return members != null ? members : Set.of();
    }

    public Map<Object, Object> getOrderRoute(UUID orderId) {
        return redisTemplate.opsForHash().entries(orderRouteKey(orderId));
    }

    public static String riderActiveOrdersKey(UUID riderId) {
        return RIDER_ACTIVE_ORDERS_PREFIX + riderId;
    }

    public static String orderRouteKey(UUID orderId) {
        return ORDER_ROUTE_PREFIX + orderId;
    }

    public static String orderClosedKey(UUID orderId) {
        return ORDER_CLOSED_PREFIX + orderId;
    }

}
