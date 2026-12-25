package com.tomato.live.dispatch.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "app.dispatch")
public record DispatchProperties(
        long offerTtlSeconds,
        long pollIntervalMs,
        long timeoutScanIntervalMs,
        long sweeperIntervalMs,
        List<Double> searchRadiiKm,
        Boolean batchingEnabled,
        Double batchMaxPickupProximityKm,
        Double batchMaxDetourKm,
        Double batchPreferenceBiasKm
)
{
    public long effectiveOfferTtlSeconds() {
        return offerTtlSeconds > 0 ? offerTtlSeconds : 30L;
    }

    public List<Double> effectiveSearchRadiiKm() {
        return (searchRadiiKm != null && !searchRadiiKm.isEmpty())
                ? searchRadiiKm
                : List.of(3.0, 6.0, 12.0);
    }

    public boolean isBatchingEnabled() {
        return Boolean.TRUE.equals(batchingEnabled);
    }

    public double effectiveBatchMaxPickupProximityKm() {
        return (batchMaxPickupProximityKm != null && batchMaxPickupProximityKm > 0)
                ? batchMaxPickupProximityKm
                : 0.8;
    }

    public double effectiveBatchMaxDetourKm() {
        return (batchMaxDetourKm != null && batchMaxDetourKm > 0)
                ? batchMaxDetourKm
                : 1.5;
    }

    public double effectiveBatchPreferenceBiasKm() {
        return (batchPreferenceBiasKm != null && batchPreferenceBiasKm >= 0)
                ? batchPreferenceBiasKm
                : 0.3;
    }
}
