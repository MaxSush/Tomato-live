package com.tomato.live.tracking;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.tracking.service.BatchRoutePlanner;
import com.tomato.live.tracking.service.BatchRoutePlanner.BatchEvaluation;
import com.tomato.live.tracking.service.BatchRoutePlanner.BatchPlan;
import com.tomato.live.tracking.service.BatchRoutePlanner.RouteOrder;
import com.tomato.live.tracking.service.EtaService;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class BatchRoutePlannerTest {

    private final EtaService etaService = new EtaService();
    private final BatchRoutePlanner planner = new BatchRoutePlanner(etaService);

    // Reference restaurant: (12.9716, 77.5946)
    private static final double P_LAT = 12.9716;
    private static final double P_LNG = 77.5946;

    @Test
    void collinearZeroDetourBatchQualifiesAndComputesSequentialEtas() {
        // Customer 1 is ~2 km north, Customer 2 is ~4 km north along the exact same line
        RouteOrder order1 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9896, P_LNG);
        RouteOrder order2 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 13.0076, P_LNG);

        BatchEvaluation eval = planner.evaluateCandidate(P_LAT, P_LNG, order1, order2, 0.8, 1.5, 0.3);

        assertThat(eval.qualifies()).isTrue();
        assertThat(eval.detour1Km()).isCloseTo(0.0, within(0.01));
        assertThat(eval.detour2Km()).isCloseTo(0.0, within(0.01));
        assertThat(eval.plan().pickupHandovers()).isEqualTo(1); // deduplicated same restaurant
        assertThat(eval.plan().firstDropoffOrderId()).isEqualTo(order1.orderId());
        assertThat(eval.plan().etaOrder2Seconds()).isGreaterThan(eval.plan().etaOrder1Seconds());
        assertThat(eval.scoreKm()).isCloseTo(0.3, within(0.01));
    }

    @Test
    void oppositeDirectionDropoffsFailDetourGate() {
        // Customer 1 is ~2 km north, Customer 2 is ~2 km south
        RouteOrder order1 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9896, P_LNG);
        RouteOrder order2 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9536, P_LNG);

        BatchEvaluation eval = planner.evaluateCandidate(P_LAT, P_LNG, order1, order2, 0.8, 1.5, 0.3);

        assertThat(eval.qualifies()).isFalse();
        assertThat(Math.max(eval.detour1Km(), eval.detour2Km())).isGreaterThan(3.5);
    }

    @Test
    void busyRiderFarFromP1ScoresWorseThanCloserIdleRiderEvenWhenP1EqualsP2() {
        // Busy rider is ~2.8 km south of Spice Hub (12.9464, 77.5946)
        RouteOrder order1 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9896, P_LNG);
        RouteOrder order2 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9986, P_LNG);

        BatchEvaluation eval = planner.evaluateCandidate(12.9464, P_LNG, order1, order2, 0.8, 1.5, 0.3);

        assertThat(eval.qualifies()).isTrue();
        // Score includes d(R, P1) (~2.8 km) + bias (0.3 km) > 3.0 km, so an idle rider at 2.2 km wins
        assertThat(eval.scoreKm()).isGreaterThan(3.0);
    }

    @Test
    void mixedReadyAndPickedUpIncludesRemainingPickupLegInBothEtas() {
        // Order 1 already PICKED_UP (drop-off 2 km north); Order 2 is READY 0.2 km north (drop-off 3 km north)
        RouteOrder pickedUpOrder = new RouteOrder(UUID.randomUUID(), OrderStatus.PICKED_UP, P_LAT, P_LNG, 12.9896, P_LNG);
        RouteOrder readyOrder = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, 12.9734, P_LNG, 12.9986, P_LNG);

        BatchPlan plan = planner.plan(P_LAT, P_LNG, pickedUpOrder, readyOrder);

        long directPickedUpEta = etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, P_LAT, P_LNG, 12.9896, P_LNG, P_LAT, P_LNG);
        assertThat(plan.pickupHandovers()).isEqualTo(1);
        assertThat(plan.etaOrder1Seconds()).isGreaterThan(directPickedUpEta); // includes 120s handover for readyOrder
        assertThat(plan.etaOrder2Seconds()).isGreaterThan(plan.etaOrder1Seconds());
    }

    @Test
    void distinctNearbyRestaurantsUseTwoPickupHandoversWhileSameRestaurantUsesOne() {
        RouteOrder sameA = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9896, P_LNG);
        RouteOrder sameB = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9986, P_LNG);

        // 0.3 km apart (> 0.005 km)
        RouteOrder nearbyB = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, 12.9743, P_LNG, 12.9986, P_LNG);

        BatchPlan samePlan = planner.plan(P_LAT, P_LNG, sameA, sameB);
        BatchPlan nearbyPlan = planner.plan(P_LAT, P_LNG, sameA, nearbyB);

        assertThat(samePlan.pickupHandovers()).isEqualTo(1);
        assertThat(nearbyPlan.pickupHandovers()).isEqualTo(2);
    }

    @Test
    void pickupProximityGateRejectsDistantRestaurantEvenWithZeroDetour() {
        // Order 1 at Spice Hub; Order 2 pickup is ~1.2 km north (> 0.8 km gate) along the same corridor
        RouteOrder order1Ready = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9986, P_LNG);
        RouteOrder order2Far = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, 12.9824, P_LNG, 13.0076, P_LNG);

        BatchEvaluation readyEval = planner.evaluateCandidate(P_LAT, P_LNG, order1Ready, order2Far, 0.8, 1.5, 0.3);
        assertThat(readyEval.qualifies()).isFalse();
        assertThat(readyEval.pickupProximityKm()).isGreaterThan(0.8);

        RouteOrder order1PickedUp = new RouteOrder(UUID.randomUUID(), OrderStatus.PICKED_UP, P_LAT, P_LNG, 12.9986, P_LNG);
        BatchEvaluation pickedUpEval = planner.evaluateCandidate(P_LAT, P_LNG, order1PickedUp, order2Far, 0.8, 1.5, 0.3);
        assertThat(pickedUpEval.qualifies()).isFalse();
        assertThat(pickedUpEval.pickupProximityKm()).isGreaterThan(0.8);
    }

    @Test
    void automaticDropoffOrderingPicksCloserCustomerFirstRegardlessOfArgumentOrder() {
        // order1 is farther (~4 km north) and order2 is closer (~2 km north)
        RouteOrder fartherOrder1 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 13.0076, P_LNG);
        RouteOrder closerOrder2 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9896, P_LNG);

        BatchPlan plan = planner.plan(P_LAT, P_LNG, fartherOrder1, closerOrder2);

        assertThat(plan.firstDropoffOrderId()).isEqualTo(closerOrder2.orderId());
        assertThat(plan.etaOrder1Seconds()).isGreaterThan(plan.etaOrder2Seconds());
        assertThat(plan.etaFor(closerOrder2.orderId())).isEqualTo(plan.etaOrder2Seconds());
        assertThat(plan.etaFor(fartherOrder1.orderId())).isEqualTo(plan.etaOrder1Seconds());
        assertThat(plan.etaFor(UUID.randomUUID())).isNull();
    }

    @Test
    void bothPickedUpOrdersSkipPickupHandoversAndDepartFromRiderGps() {
        RouteOrder order1 = new RouteOrder(UUID.randomUUID(), OrderStatus.PICKED_UP, P_LAT, P_LNG, 13.0076, P_LNG);
        RouteOrder order2 = new RouteOrder(UUID.randomUUID(), OrderStatus.PICKED_UP, P_LAT, P_LNG, 12.9896, P_LNG);

        // Rider is already halfway north at 12.9806
        BatchPlan plan = planner.plan(12.9806, P_LNG, order1, order2);

        long directCloserEta = etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, P_LAT, P_LNG, 12.9896, P_LNG, 12.9806, P_LNG);
        assertThat(plan.pickupHandovers()).isZero();
        assertThat(plan.pickupLegKm()).isZero();
        assertThat(plan.firstDropoffOrderId()).isEqualTo(order2.orderId());
        assertThat(plan.etaOrder2Seconds()).isEqualTo(directCloserEta);
        assertThat(plan.etaOrder1Seconds()).isGreaterThan(plan.etaOrder2Seconds() + EtaService.DROPOFF_HANDOVER_SECONDS);
    }

    @Test
    void bothReadyAtDistinctRestaurantsChoosesShorterPickupOrderAndClampsDetour() {
        // Rider at P2 (12.9743); P1 is 0.3 km south (12.9716); drop-offs continue south so R -> P2 -> P1 is strictly shorter
        RouteOrder order1 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, P_LAT, P_LNG, 12.9600, P_LNG);
        RouteOrder order2 = new RouteOrder(UUID.randomUUID(), OrderStatus.READY, 12.9743, P_LNG, 12.9500, P_LNG);

        BatchEvaluation eval = planner.evaluateCandidate(12.9743, P_LNG, order1, order2, 0.8, 1.5, 0.0);

        assertThat(eval.qualifies()).isTrue();
        assertThat(eval.plan().pickupHandovers()).isEqualTo(2);
        assertThat(eval.detour1Km()).isGreaterThanOrEqualTo(0.0);
        assertThat(eval.detour2Km()).isGreaterThanOrEqualTo(0.0);
        // Pickup leg must be R -> P2 (0 km) -> P1 (0.3 km) = 0.3 km (not R -> P1 -> P2 = 0.6 km)
        assertThat(eval.plan().pickupLegKm()).isCloseTo(0.3, within(0.02));
    }
}