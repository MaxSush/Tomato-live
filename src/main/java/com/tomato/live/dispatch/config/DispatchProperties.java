package com.tomato.live.dispatch.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "app.dispatch")
public record DispatchProperties(
        long offerTtlSeconds,
        long pollIntervalMs,
        long timeoutScanIntervalMs,
        long sweeperIntervalMs,
        List<Double> searchRadiiKm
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
}
