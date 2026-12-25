package com.tomato.live.tracking;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.tracking.service.EtaService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EtaServiceTest {

    private final EtaService etaService = new EtaService();

    // Restaurant (12.9750, 77.5946) -> Customer (12.9950, 77.5946) (~2.22 km apart)
    private static final double PICKUP_LAT = 12.9750;
    private static final double PICKUP_LNG = 77.5946;
    private static final double DROPOFF_LAT = 12.9950;
    private static final double DROPOFF_LNG = 77.5946;

    @Test
    void etaDecreasesMonotonicallyAcrossOrderLifecycleAndRiderApproach() {
        Long placedEta = etaService.computeEtaSeconds(
                OrderStatus.PLACED, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null);
        Long acceptedEta = etaService.computeEtaSeconds(
                OrderStatus.ACCEPTED, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null);
        Long readyUnassignedEta = etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null);

        // Rider moves closer to restaurant while READY
        Long readyFarEta = etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, 12.9600, 77.5946);
        Long readyNearEta = etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, 12.9720, 77.5946);

        // Rider picks up and moves closer to customer while PICKED_UP
        Long pickedUpStartEta = etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, PICKUP_LAT, PICKUP_LNG);
        Long pickedUpMidwayEta = etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, 12.9850, 77.5946);
        Long pickedUpAlmostThereEta = etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, 12.9930, 77.5946);

        Long deliveredEta = etaService.computeEtaSeconds(
                OrderStatus.DELIVERED, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, DROPOFF_LAT, DROPOFF_LNG);
        Long cancelledEta = etaService.computeEtaSeconds(
                OrderStatus.CANCELLED, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null);

        assertThat(placedEta).isGreaterThan(acceptedEta);
        assertThat(acceptedEta).isGreaterThan(readyUnassignedEta);
        assertThat(readyFarEta).isGreaterThan(readyNearEta);
        assertThat(readyNearEta).isGreaterThan(pickedUpStartEta);
        assertThat(pickedUpStartEta).isGreaterThan(pickedUpMidwayEta);
        assertThat(pickedUpMidwayEta).isGreaterThan(pickedUpAlmostThereEta);
        assertThat(pickedUpAlmostThereEta).isPositive();
        assertThat(deliveredEta).isZero();
        assertThat(cancelledEta).isNull();
    }

    @Test
    void returnsZeroForDeliveredRegardlessOfCoordsAndNullForCancelledOrNullStatus() {
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.DELIVERED, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null))
                .isZero();
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.CANCELLED, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, PICKUP_LAT, PICKUP_LNG))
                .isNull();
        assertThat(etaService.computeEtaSeconds(
                null, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null))
                .isNull();
    }

    @Test
    void usesFallbackBuffersWhenRiderCoordinatesAreMissingOrPartiallyNull() {
        long deliveryLeg = etaService.travelSeconds(
                etaService.haversineKm(PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG));

        // READY without coordinates uses 300s buffer; with partial null coordinates falls back cleanly
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null))
                .isEqualTo(300L + deliveryLeg);
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, PICKUP_LAT, null))
                .isEqualTo(300L + deliveryLeg);
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, PICKUP_LNG))
                .isEqualTo(300L + deliveryLeg);

        // READY with rider already at restaurant uses only the 120s handover + delivery leg
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.READY, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, PICKUP_LAT, PICKUP_LNG))
                .isEqualTo(120L + deliveryLeg);

        // PICKED_UP without coordinates or with partial null coordinates uses delivery leg
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, null, null))
                .isEqualTo(deliveryLeg);
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, DROPOFF_LAT, null))
                .isEqualTo(deliveryLeg);

        // PICKED_UP with rider at dropoff returns 0
        assertThat(etaService.computeEtaSeconds(
                OrderStatus.PICKED_UP, PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG, DROPOFF_LAT, DROPOFF_LNG))
                .isZero();
    }

    @Test
    void haversineAndTravelSecondsHandleSymmetryAndZeroThresholds() {
        double ab = etaService.haversineKm(PICKUP_LAT, PICKUP_LNG, DROPOFF_LAT, DROPOFF_LNG);
        double ba = etaService.haversineKm(DROPOFF_LAT, DROPOFF_LNG, PICKUP_LAT, PICKUP_LNG);

        assertThat(ab).isEqualTo(ba).isBetween(2.1, 2.35);
        assertThat(etaService.haversineKm(PICKUP_LAT, PICKUP_LNG, PICKUP_LAT, PICKUP_LNG)).isZero();
        assertThat(etaService.travelSeconds(0.0)).isZero();
        assertThat(etaService.travelSeconds(0.005)).isZero();
        assertThat(etaService.travelSeconds(0.01)).isGreaterThanOrEqualTo(1L);
    }
}