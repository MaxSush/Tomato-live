package com.tomato.live.tracking.service;

import com.tomato.live.orders.entity.OrderStatus;
import org.springframework.stereotype.Service;

@Service
public class EtaService {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double URBAN_ROAD_FACTOR = 1.3;
    private static final double DEFAULT_SPEED_KMH = 20.0;

    private static final long PLACED_PREP_BUFFER_SECONDS = 900L;
    private static final long ACCEPTED_PREP_BUFFER_SECONDS = 600L;
    private static final long READY_UNASSIGNED_BUFFER_SECONDS = 300L;

    public static final long READY_PICKUP_HANDOVER_SECONDS = 120L;
    public static final long DROPOFF_HANDOVER_SECONDS = 60L;
    public static final double SAME_LOCATION_KM = 0.005;

    public Long computeEtaSeconds(OrderStatus status, double pickupLat, double pickupLng, double dropoffLat, double dropoffLng, Double riderLat, Double riderLng)
    {
        if (status == null || status == OrderStatus.CANCELLED) {
            return null;
        }
        if (status == OrderStatus.DELIVERED) {
            return 0L;
        }

        double restaurantToCustomerKm = haversineKm(pickupLat, pickupLng, dropoffLat, dropoffLng);
        long deliveryLegSeconds = travelSeconds(restaurantToCustomerKm);
        return switch (status) {
            case PLACED -> PLACED_PREP_BUFFER_SECONDS + deliveryLegSeconds;
            case ACCEPTED -> ACCEPTED_PREP_BUFFER_SECONDS + deliveryLegSeconds;
            case READY -> {
                if (riderLat != null && riderLng != null) {
                    long riderToRestaurantSeconds = travelSeconds(haversineKm(riderLat, riderLng, pickupLat, pickupLng));
                    yield riderToRestaurantSeconds + READY_PICKUP_HANDOVER_SECONDS + deliveryLegSeconds;
                }
                yield READY_UNASSIGNED_BUFFER_SECONDS + deliveryLegSeconds;
            }
            case PICKED_UP -> {
                if (riderLat != null && riderLng != null) {
                    yield travelSeconds(haversineKm(riderLat, riderLng, dropoffLat, dropoffLng));
                }
                yield deliveryLegSeconds;
            }
            case DELIVERED -> 0L;
            case CANCELLED -> null;
        };
    }

    public double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double sinLat = Math.sin(dLat / 2.0);
        double sinLng = Math.sin(dLng / 2.0);
        double a = sinLat * sinLat + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * sinLng * sinLng;
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_KM * c;
    }

    public long travelSeconds(double straightLineKm) {
        if (straightLineKm <= 0.005) {
            return 0L;
        }
        double roadKm = straightLineKm * URBAN_ROAD_FACTOR;
        return Math.max(1L, Math.round((roadKm / DEFAULT_SPEED_KMH) * 3600.0));
    }

}