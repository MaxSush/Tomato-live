package com.tomato.live.tracking.service;

import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class BatchRoutePlanner {

    private final EtaService etaService;

    public BatchRoutePlanner(EtaService etaService) {
        this.etaService = etaService;
    }

    public record RouteOrder(
            UUID orderId,
            OrderStatus status,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng
    )
    {
        public static RouteOrder from(Order order) {
            return new RouteOrder(
                    order.getId(),
                    order.getStatus(),
                    order.getPickupLat(),
                    order.getPickupLng(),
                    order.getDropoffLat(),
                    order.getDropoffLng()
            );
        }
    }

    public record BatchPlan(
            RouteOrder order1,
            RouteOrder order2,
            double pickupLegKm,
            int pickupHandovers,
            double distToOrder1Km,
            double distToOrder2Km,
            double totalKm,
            long etaOrder1Seconds,
            long etaOrder2Seconds,
            UUID firstDropoffOrderId
    ) {
        public Long etaFor(UUID orderId) {
            if (order1.orderId().equals(orderId)) {
                return etaOrder1Seconds;
            }
            if (order2.orderId().equals(orderId)) {
                return etaOrder2Seconds;
            }
            return null;
        }
    }

    public record BatchEvaluation(
            boolean qualifies,
            double scoreKm,
            double fallbackScoreKm,
            double pickupProximityKm,
            double detour1Km,
            double detour2Km,
            BatchPlan plan
    ) {}

    /**
     * Evaluates whether a busy rider carrying existingOrder (READY or PICKED_UP) can cleanly
     * batch candidateOrder (READY) and computes an effective travel score comparable to an idle rider's d(R, P2).
     */
    public BatchEvaluation evaluateCandidate(
            double riderLat,
            double riderLng,
            RouteOrder existingOrder,
            RouteOrder candidateOrder,
            double maxPickupProximityKm,
            double maxDetourKm,
            double preferenceBiasKm)
    {
        BatchPlan plan = plan(riderLat, riderLng, existingOrder, candidateOrder);

        // 1. Pickup proximity gate (distinct from total travel score)
        double pickupProximityKm = (existingOrder.status() == OrderStatus.READY)
                ? etaService.haversineKm(existingOrder.pickupLat(), existingOrder.pickupLng(), candidateOrder.pickupLat(), candidateOrder.pickupLng())
                : etaService.haversineKm(riderLat, riderLng, candidateOrder.pickupLat(), candidateOrder.pickupLng());

        // 2. Per-order solo remaining distances
        double solo1Km = (existingOrder.status() == OrderStatus.READY)
                ? etaService.haversineKm(riderLat, riderLng, existingOrder.pickupLat(), existingOrder.pickupLng())
                + etaService.haversineKm(existingOrder.pickupLat(), existingOrder.pickupLng(), existingOrder.dropoffLat(), existingOrder.dropoffLng())
                : etaService.haversineKm(riderLat, riderLng, existingOrder.dropoffLat(), existingOrder.dropoffLng());

        double solo2Km = etaService.haversineKm(riderLat, riderLng, candidateOrder.pickupLat(), candidateOrder.pickupLng())
                + etaService.haversineKm(candidateOrder.pickupLat(), candidateOrder.pickupLng(), candidateOrder.dropoffLat(), candidateOrder.dropoffLng());

        // 3. Clamp incremental detours to >= 0.0 to prevent Haversine rounding noise from breaking triangle inequality
        double detour1Km = Math.max(0.0, plan.distToOrder1Km() - solo1Km);
        double detour2Km = Math.max(0.0, plan.distToOrder2Km() - solo2Km);

        boolean qualifies = pickupProximityKm <= maxPickupProximityKm
                && detour1Km <= maxDetourKm
                && detour2Km <= maxDetourKm;

        double totalDetourKm = detour1Km + detour2Km;
        double fallbackScoreKm = plan.pickupLegKm() + totalDetourKm;
        double scoreKm = fallbackScoreKm + Math.max(0.0, preferenceBiasKm);

        return new BatchEvaluation(
                qualifies,
                scoreKm,
                fallbackScoreKm,
                pickupProximityKm,
                detour1Km,
                detour2Km,
                plan
        );
    }

    /**
     * Solves the optimal 2-order pickup + drop-off sequence and sequential Stop 1 -> Stop 2 ETAs.
     */
    public BatchPlan plan(double riderLat, double riderLng, RouteOrder order1, RouteOrder order2) {

        boolean ready1 = order1.status() == OrderStatus.READY;
        boolean ready2 = order2.status() == OrderStatus.READY;

        if (!ready1 && !ready2) {
            // Both PICKED_UP: depart directly from rider's current GPS
            return bestDropoffPlan(order1, order2, 0.0, 0, riderLat, riderLng);
        }

        if (ready1 && !ready2) {
            // Order 1 READY, Order 2 PICKED_UP: must pick up Order 1 before dropping off either order
            double pickupLegKm = etaService.haversineKm(riderLat, riderLng, order1.pickupLat(), order1.pickupLng());
            return bestDropoffPlan(order1, order2, pickupLegKm, 1, order1.pickupLat(), order1.pickupLng());
        }

        if (!ready1) {
            // Order 1 PICKED_UP, Order 2 READY: must pick up Order 2 before dropping off either order
            double pickupLegKm = etaService.haversineKm(riderLat, riderLng, order2.pickupLat(), order2.pickupLng());
            return bestDropoffPlan(order1, order2, pickupLegKm, 1, order2.pickupLat(), order2.pickupLng());
        }

        // Both READY: evaluate both pickup orders (R->P1->P2 vs R->P2->P1) x both drop-off orders
        double distP1P2 = etaService.haversineKm(order1.pickupLat(), order1.pickupLng(), order2.pickupLat(), order2.pickupLng());
        int pickupHandovers = distP1P2 <= EtaService.SAME_LOCATION_KM ? 1 : 2;

        double pickup1Then2Km = etaService.haversineKm(riderLat, riderLng, order1.pickupLat(), order1.pickupLng()) + distP1P2;
        BatchPlan planP1ThenP2 = bestDropoffPlan(order1, order2, pickup1Then2Km, pickupHandovers, order2.pickupLat(), order2.pickupLng());

        double pickup2Then1Km = etaService.haversineKm(riderLat, riderLng, order2.pickupLat(), order2.pickupLng()) + distP1P2;
        BatchPlan planP2ThenP1 = bestDropoffPlan(order1, order2, pickup2Then1Km, pickupHandovers, order1.pickupLat(), order1.pickupLng());

        return planP1ThenP2.totalKm() <= planP2ThenP1.totalKm() ? planP1ThenP2 : planP2ThenP1;
    }

    private BatchPlan bestDropoffPlan(
            RouteOrder order1,
            RouteOrder order2,
            double pickupLegKm,
            int pickupHandovers,
            double departLat,
            double departLng)
    {
        double dDepartToD1 = etaService.haversineKm(departLat, departLng, order1.dropoffLat(), order1.dropoffLng());
        double dDepartToD2 = etaService.haversineKm(departLat, departLng, order2.dropoffLat(), order2.dropoffLng());
        double dD1ToD2 = etaService.haversineKm(order1.dropoffLat(), order1.dropoffLng(), order2.dropoffLat(), order2.dropoffLng());

        long pickupSeconds = etaService.travelSeconds(pickupLegKm) + (pickupHandovers * EtaService.READY_PICKUP_HANDOVER_SECONDS);
        long dropoffGapSeconds = EtaService.DROPOFF_HANDOVER_SECONDS + etaService.travelSeconds(dD1ToD2);

        // Ordering A: Stop 1 = Order 1 -> Stop 2 = Order 2
        double aDist1 = pickupLegKm + dDepartToD1;
        double aDist2 = aDist1 + dD1ToD2;
        long aEta1 = pickupSeconds + etaService.travelSeconds(dDepartToD1);
        long aEta2 = aEta1 + dropoffGapSeconds;

        // Ordering B: Stop 1 = Order 2 -> Stop 2 = Order 1
        double bDist2 = pickupLegKm + dDepartToD2;
        double bDist1 = bDist2 + dD1ToD2;
        long bEta2 = pickupSeconds + etaService.travelSeconds(dDepartToD2);
        long bEta1 = bEta2 + dropoffGapSeconds;

        if (aDist2 <= bDist1) {
            return new BatchPlan(
                    order1, order2, pickupLegKm, pickupHandovers,
                    aDist1, aDist2, aDist2,
                    aEta1, aEta2, order1.orderId()
            );
        }
        return new BatchPlan(
                order1, order2, pickupLegKm, pickupHandovers,
                bDist1, bDist2, bDist1,
                bEta1, bEta2, order2.orderId()
        );
    }
}
