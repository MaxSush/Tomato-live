package com.tomato.live.locations.service;

import com.tomato.live.locations.config.LocationProperties;
import com.tomato.live.locations.dto.NearbyRider;
import com.tomato.live.locations.dto.RiderLocationResponse;
import com.tomato.live.locations.dto.RiderLocationSnapshot;
import com.tomato.live.tracking.service.TrackingPublisher;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;


@Service
public class LocationService {

    public static final String RIDERS_GEO_KEY = "riders:geo";
    private static final String RIDER_ONLINE_PREFIX = "riders:online:";
    private static final String RIDER_META_PREFIX = "riders:meta:";
    private static final DefaultRedisScript<Long> PRUNE_IF_OFFLINE_SCRIPT = new DefaultRedisScript<>(
            """
            for i = 1, #ARGV do
                if redis.call('EXISTS', KEYS[i + 1]) == 0 then
                    redis.call('ZREM', KEYS[1], ARGV[i])
                end
            end
            return 1
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final TrackingPublisher trackingPublisher;
    private final Duration offlineTtl;
    private final Duration metaTtl;

    public LocationService(StringRedisTemplate redisTemplate, LocationProperties properties, TrackingPublisher trackingPublisher) {
        this.trackingPublisher = trackingPublisher;
        long ttlSeconds = (properties.offlineTtlSeconds() > 0) ? properties.offlineTtlSeconds() : 60L;
        this.redisTemplate = redisTemplate;
        this.offlineTtl = Duration.ofSeconds(ttlSeconds);
        this.metaTtl = Duration.ofSeconds(Math.max(ttlSeconds * 2, 300L));
    }

    public RiderLocationResponse updateLocation(UUID riderId, double lat, double lng)
    {
        Instant now = Instant.now();
        String id = riderId.toString();

        // Set online TTL before GEOADD so an overlapping prune never drops a reconnecting rider
        redisTemplate.opsForValue().set(onlineKey(id), "1", offlineTtl);
        // Redis GEO strictly takes (longitude, latitude)
        redisTemplate.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), id);

        String metaKey = metaKey(id);
        redisTemplate.opsForHash().putAll(metaKey, Map.of(
                "lat", Double.toString(lat),
                "lng", Double.toString(lng),
                "updated_at", now.toString()
        ));
        redisTemplate.expire(metaKey, metaTtl);

        trackingPublisher.publishRiderLocationUpdate(riderId, lat, lng, now);

        return new RiderLocationResponse(riderId, lat, lng, true, now);
    }

    public List<NearbyRider> findNearestOnlineRiders(double lat, double lng, double radiusKm, int limit)
    {
        if (limit <= 0 || radiusKm <= 0) {
            return List.of();
        }

        GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().search(
                RIDERS_GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                        .includeDistance()
                        .includeCoordinates()
                        .sortAscending()
        );

        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> candidates = results.getContent();
        List<String> onlineKeys = candidates.stream()
                .map(r -> onlineKey(r.getContent().getName()))
                .toList();

        // Single round-trip batch liveness check across all spatial candidates
        List<String> liveness = redisTemplate.opsForValue().multiGet(onlineKeys);

        List<NearbyRider> onlineRiders = new ArrayList<>();
        List<String> staleRiderIds = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            GeoResult<RedisGeoCommands.GeoLocation<String>> entry = candidates.get(i);
            String memberId = entry.getContent().getName();
            boolean isOnline = (liveness != null) && (i < liveness.size()) && (liveness.get(i) != null);

            if (!isOnline) {
                staleRiderIds.add(memberId);
                continue;
            }

            if (onlineRiders.size() < limit) {
                Point point = entry.getContent().getPoint();
                double distanceKm = (entry.getDistance() != null) ? entry.getDistance().getValue() : 0.0;
                onlineRiders.add(new NearbyRider(
                        UUID.fromString(memberId),
                        point.getY(), // latitude
                        point.getX(), // longitude
                        distanceKm
                ));
            }
        }

        // Atomically prune only riders whose online TTL key is still missing
        if (!staleRiderIds.isEmpty()) {
            List<String> keys = new ArrayList<>(staleRiderIds.size() + 1);
            keys.add(RIDERS_GEO_KEY);
            for (String staleId : staleRiderIds) {
                keys.add(onlineKey(staleId));
            }
            redisTemplate.execute(PRUNE_IF_OFFLINE_SCRIPT, keys, staleRiderIds.toArray());
        }

        return onlineRiders;
    }

    public Optional<RiderLocationSnapshot> getRiderLocation(UUID riderId)
    {
        String id = riderId.toString();
        Map<Object, Object> meta = redisTemplate.opsForHash().entries(metaKey(id));
        if (meta.isEmpty() || !meta.containsKey("lat") || !meta.containsKey("lng")) {
            return Optional.empty();
        }

        boolean online = Boolean.TRUE.equals(redisTemplate.hasKey(onlineKey(id)));
        double lat = Double.parseDouble(meta.get("lat").toString());
        double lng = Double.parseDouble(meta.get("lng").toString());
        Instant updatedAt = meta.containsKey("updated_at")
                ? Instant.parse(meta.get("updated_at").toString())
                : null;

        return Optional.of(new RiderLocationSnapshot(riderId, lat, lng, online, updatedAt));
    }

    public String onlineKey(String riderId) {
        return RIDER_ONLINE_PREFIX + riderId;
    }

    public String metaKey(String riderId) {
        return RIDER_META_PREFIX + riderId;
    }

}
